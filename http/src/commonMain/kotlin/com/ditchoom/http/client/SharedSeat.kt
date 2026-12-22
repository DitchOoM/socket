@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalHttpApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.NotProcessed
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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

    /** Still dialling when a race stopped waiting for it alone. */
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
    private val site: Site,
    private val makings: Makings,
    private val dial: suspend () -> Seated,
) {
    private sealed interface Now {
        object Vacant : Now

        class Dialling : Now {
            val came = CompletableDeferred<Came>()

            val job = CompletableDeferred<Job>()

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

    private val now = AtomicReference<Now>(Now.Vacant)

    /** Every connection made here and not over yet: the one in the place, and those that left it. */
    private val alive = AtomicReference<List<SharedConnection>>(emptyList())

    /** A place on the connection there is. */
    fun tryTake(into: Exchange): Boolean {
        val on = now.load()
        if (on !is Now.On) return false
        if (!on.connection.take()) {
            now.compareAndSet(on, Now.Vacant).let { }
            return false
        }
        into.lease.given(on.connection, 0, on.connection.idleNanos())
        return true
    }

    /** Waits for the connection: the dial under way, or one begun here; one that was given up is waited out, and dialled again. */
    suspend fun dialled(): Came {
        while (true) {
            when (val at = now.load()) {
                is Now.On -> return Came.Up
                is Now.Dialling -> if (at.join()) return awaited(at) else at.job.await().join()
                Now.Vacant -> {
                    val next = Now.Dialling()
                    if (now.compareAndSet(at, next)) {
                        begin(next)
                        if (next.join()) return awaited(next)
                    }
                }
            }
        }
    }

    private suspend fun awaited(dialling: Now.Dialling): Came {
        try {
            return dialling.came.await()
        } finally {
            dialling.left()
        }
    }

    /** A race was won elsewhere: a dial only the race waited for ends, and a connection that never carried a call is closed. */
    fun giveUp() {
        when (val at = now.load()) {
            Now.Vacant -> Unit
            is Now.Dialling -> at.giveUp()
            is Now.On -> at.connection.retireUnused()
        }
    }

    private fun begin(dialling: Now.Dialling) {
        site.holdMore()
        dialling.job.complete(
            // It always runs, even when it was given up before it began: it is what says that the dial is over.
            makings.scope.launch(start = CoroutineStart.ATOMIC) {
                var seated: Seated = Seated.Failed(NotProcessed(EndCode.None))
                try {
                    seated = dial()
                } finally {
                    took(dialling, seated)
                }
            },
        )
        // The client closed between its caller's check and here: it may not have seen this dial.
        if (makings.state.isClosed) close(dialling)
    }

    private fun took(
        dialling: Now.Dialling,
        seated: Seated,
    ) {
        when (seated) {
            is Seated.On -> {
                val connection = seated.connection
                add(connection)
                makings.scope.launch {
                    connection.connection.awaitEnd().let { }
                    over(connection)
                }
                now.compareAndSet(dialling, Now.On(connection)).let { }
                connection.startReaper()
                if (makings.state.isClosed) connection.retire()
                dialling.came.complete(if (makings.state.isClosed) Came.Closed else Came.Up)
            }
            Seated.Http11 -> {
                now.compareAndSet(dialling, Now.Vacant).let { }
                dialling.came.complete(Came.Http11)
                site.release()
            }
            is Seated.Failed -> {
                now.compareAndSet(dialling, Now.Vacant).let { }
                dialling.came.complete(if (makings.state.isClosed) Came.Closed else Came.Failed(seated.why))
                site.release()
            }
        }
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
    private fun close(dialling: Now.Dialling) {
        dialling.came.complete(Came.Closed)
        if (dialling.job.isCompleted) dialling.job.getCompleted().cancel()
    }

    fun stopLending() {
        val at = now.load()
        if (at is Now.Dialling) close(at)
        for (connection in alive.load()) connection.retire()
    }

    fun cut() {
        val at = now.load()
        if (at is Now.Dialling) close(at)
        for (connection in alive.load()) connection.connection.abort()
    }

    suspend fun awaitEnd() {
        val at = now.load()
        if (at is Now.Dialling && at.job.isCompleted) at.job.getCompleted().join()
        for (connection in alive.load()) connection.connection.awaitEnd().let { }
    }
}
