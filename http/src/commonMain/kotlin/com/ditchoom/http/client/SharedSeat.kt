@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class, InternalHttpApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NotProcessed
import com.ditchoom.io.Begins
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch

/** What a dial for a [SharedSeat] made. */
internal sealed interface Seated {
    class On(
        val connection: SharedConnection,
    ) : Seated

    /** The server picked HTTP/1.1. */
    object Http11 : Seated

    class Failed(
        val why: Failure,
    ) : Seated
}

/** What a caller who waited for a dial is told. */
internal sealed interface Came {
    object Up : Came

    object Http11 : Came

    /** Still dialing when a race stopped waiting for it alone. */
    object NotYet : Came

    /** For one call: it waited as long as [PoolLimits.wait] allows. The dial goes on. */
    object TooSlow : Came

    object Closed : Came

    class Failed(
        val why: Failure,
    ) : Came
}

/**
 * The place of an origin's one shared connection: vacant, being dialled (every caller waits for the one dial, which goes on when a caller
 * leaves), or taken. Connections that left the place finish the calls they carry; the client's end waits for them too.
 */
internal class SharedSeat(
    /** Held while a dial runs and for each connection made here. */
    private val site: Held,
    private val makings: Makings,
    private val dial: suspend () -> Seated,
) {
    private sealed interface Now {
        object Vacant : Now

        class Dialing(
            /** The connection this dial was begun beside, still waited for: its late sign of life ends the dial. */
            val beside: Beside,
        ) : Now {
            val came = CompletableDeferred<Came>()

            val job = CompletableDeferred<Job>()

            fun isBeside(connection: SharedConnection): Boolean = beside is Beside.Suspect && beside.connection === connection

            /** How many wait for it, or [GIVEN_UP] and below: one word, so that nobody joins a dial that is being given up. */
            private val waiting = AtomicInt(0)

            /** Waits for it with the others; false when it was given up. */
            fun join(): Boolean {
                while (true) {
                    val n = waiting.load()
                    if (n < 0) return false
                    if (waiting.compareAndSet(n, n + 1)) return true
                }
            }

            fun left() = waiting.decrementAndFetch().let { }

            /** Ends it when at most one waits for it, the race that gives it up; one that others wait for too is theirs. */
            fun giveUp() {
                while (true) {
                    val n = waiting.load()
                    if (n !in 0..1) return
                    if (waiting.compareAndSet(n, GIVEN_UP)) break
                }
                if (job.isCompleted) job.getCompleted().cancel()
            }

            private companion object {
                const val GIVEN_UP = -2
            }
        }

        class On(
            val connection: SharedConnection,
        ) : Now
    }

    private sealed interface Beside {
        object Nothing : Beside

        class Suspect(
            val connection: SharedConnection,
        ) : Beside
    }

    private val now = AtomicReference<Now>(Now.Vacant)

    /** Every connection made here and not over yet: the one in the place, and those that left it. */
    private val alive = AtomicReference<List<SharedConnection>>(emptyList())

    /** A place on the connection there is. */
    fun tryTake(into: Exchange): Boolean {
        val on = now.load()
        if (on !is Now.On) return false
        when (on.connection.take()) {
            Taken.Got -> Unit
            Taken.NotNow, Taken.Passed -> return false
            Taken.Gone -> {
                now.compareAndSet(on, Now.Vacant).let { }
                return false
            }
        }
        into.lease.given(on.connection, 0, on.connection.idleNanos())
        return true
    }

    /**
     * Waits for a connection that takes calls: the one there is, once it gave the sign of life it is asked for, the dial under way, or one
     * begun here; one that was given up is waited out, and dialled again. A suspect connection whose time is up is not given up: a dial is
     * begun beside it, and whichever is ready first takes the calls (a late sign of life ends the dial). [told] hears which it waits for.
     */
    suspend fun dialled(told: CallMeter): Came {
        while (true) {
            when (val at = now.load()) {
                is Now.On -> {
                    if (at.connection.connection.standing is ConnectionStanding.Suspect) told.waits(CallWord.FOR_CONNECTION)
                    when (at.connection.settled()) {
                        Taken.Got -> return Came.Up
                        Taken.Gone -> now.compareAndSet(at, Now.Vacant).let { }
                        // Not retired: a sign of life that comes before the new connection is up wins.
                        Taken.Passed -> {
                            val next = Now.Dialing(Beside.Suspect(at.connection))
                            if (now.compareAndSet(at, next)) {
                                begin(next)
                                if (next.join()) return awaited(next, told)
                            }
                        }
                        Taken.NotNow -> Unit
                    }
                }
                is Now.Dialing -> if (at.join()) return awaited(at, told) else at.job.await().join()
                Now.Vacant -> {
                    val next = Now.Dialing(Beside.Nothing)
                    if (now.compareAndSet(at, next)) {
                        begin(next)
                        if (next.join()) return awaited(next, told)
                    }
                }
            }
        }
    }

    private suspend fun awaited(
        dialing: Now.Dialing,
        told: CallMeter,
    ): Came {
        told.waits(CallWord.CONNECTING)
        try {
            return dialing.came.await()
        } finally {
            dialing.left()
        }
    }

    /** A race was won elsewhere: a dial only the race waited for ends, and a connection that never carried a call is closed. */
    fun giveUp() {
        when (val at = now.load()) {
            Now.Vacant -> Unit
            is Now.Dialing -> at.giveUp()
            is Now.On -> at.connection.retireUnused()
        }
    }

    private fun begin(dialing: Now.Dialing) {
        site.holdMore()
        var seated: Seated = Seated.Failed(NotProcessed(EndCode.None))
        dialing.job.complete(makings.scope.startOwed(begins = Begins.WhileActive, work = { seated = dial() }) { took(dialing, seated) })
        // The client closed between its caller's check and here: it may not have seen this dial.
        if (makings.state.isClosed) close(dialing)
        when (val beside = dialing.beside) {
            Beside.Nothing -> Unit
            is Beside.Suspect ->
                makings.scope.startOwed(
                    begins = Begins.WhileActive,
                    work = { beside.connection.connection.awaitSign() },
                ) { answered(beside.connection) }
        }
    }

    /**
     * The connection a dial was begun beside gave its sign of life, or ended: when the place is that of a dial beside it (this one, or one
     * begun after this one failed) and the connection is well, it takes the place back, the dial is given up and the callers that waited for
     * the dial go on it. Otherwise it is not the place's (the dial won, or the place is another's): it takes no new call, says its goodbye
     * when the last it carries ends, and so is never a live connection that nobody can use or end. The connection the place was given back
     * to stays.
     */
    private fun answered(suspect: SharedConnection) {
        while (true) {
            val at = now.load()
            if (at is Now.On && at.connection === suspect) return
            val isWell = suspect.connection.standing === ConnectionStanding.Open
            if (at !is Now.Dialing || !at.isBeside(suspect) || !isWell) return suspect.retire()
            // The dial may fail this moment and leave the place to the connection itself: looked at again.
            if (!now.compareAndSet(at, Now.On(suspect))) continue
            at.came.complete(Came.Up)
            if (at.job.isCompleted) at.job.getCompleted().cancel()
            return
        }
    }

    private fun took(
        dialing: Now.Dialing,
        seated: Seated,
    ) {
        when (seated) {
            is Seated.On -> {
                val connection = seated.connection
                add(connection)
                makings.scope.startOwed(
                    begins = Begins.WhileActive,
                    work = { connection.connection.awaitEnd().let { } },
                ) { over(connection) }
                // The place is not this dial's any more (the connection it was begun beside answered): nothing was ever asked of this one.
                if (!now.compareAndSet(dialing, Now.On(connection))) connection.retireUnused()
                connection.connection.whenOutlived(connection::retire)
                connection.startReaper()
                if (makings.state.isClosed) connection.retire()
                dialing.came.complete(if (makings.state.isClosed) Came.Closed else Came.Up)
            }
            Seated.Http11 -> {
                now.compareAndSet(dialing, Now.Vacant).let { }
                dialing.came.complete(Came.Http11)
                site.release()
            }
            is Seated.Failed -> {
                // A dial beside a suspect connection that found no network leaves the place to it: it may answer a moment later.
                now.compareAndSet(dialing, placeAfterAFailedDial(dialing.beside)).let { }
                dialing.came.complete(if (makings.state.isClosed) Came.Closed else Came.Failed(seated.why))
                site.release()
            }
        }
    }

    private fun placeAfterAFailedDial(beside: Beside): Now =
        when (beside) {
            Beside.Nothing -> Now.Vacant
            is Beside.Suspect -> Now.On(beside.connection)
        }

    private fun add(connection: SharedConnection) {
        while (true) {
            val before = alive.load()
            if (alive.compareAndSet(before, before + connection)) return
        }
    }

    private fun over(connection: SharedConnection) {
        val at = now.load()
        if (at is Now.On && at.connection === connection) now.compareAndSet(at, Now.Vacant).let { }
        while (true) {
            val before = alive.load()
            if (alive.compareAndSet(before, before - connection)) break
        }
        site.release()
    }

    // A dial under way when the client ends has no call to carry: its callers are told, and it ends with its coroutine.
    private fun close(dialing: Now.Dialing) {
        dialing.came.complete(Came.Closed)
        if (dialing.job.isCompleted) dialing.job.getCompleted().cancel()
    }

    fun stopLending() {
        val at = now.load()
        if (at is Now.Dialing) close(at)
        for (connection in alive.load()) connection.retire()
    }

    fun cut() {
        val at = now.load()
        if (at is Now.Dialing) close(at)
        for (connection in alive.load()) connection.connection.abort()
    }

    suspend fun awaitEnd() {
        val at = now.load()
        if (at is Now.Dialing && at.job.isCompleted) at.job.getCompleted().join()
        for (connection in alive.load()) connection.connection.awaitEnd().let { }
    }
}
