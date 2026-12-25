@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/** What makes the offline passes of a session run. */
internal sealed interface OfflinePasses {
    /** Something to do: an operation submitted or cancelled, an append settled, a time that came. */
    object AsNeeded : OfflinePasses

    /** The recording being replayed, and nothing else ([Session.replayOfflinePass]). */
    object AsRecorded : OfflinePasses
}

/**
 * The session's lane while no link is up. A pass runs in a coroutine of its own on the session's dispatcher, started when there is
 * something to do and gone when it is done; for the earliest time something is due, one [OneShot] of the transport's clock is kept.
 * While nothing waits there is no coroutine, no timer and no thread.
 *
 * One word says whose the lane is, and every change of it is one compare-and-set. A link that comes up, and the session's own loop
 * when a dial is over, take the lane before they touch anything a pass touches ([await]): at once when no pass runs; else the pass
 * finishes, commits, and hands it over. Until [open] gives it back no pass starts; what was submitted meanwhile is the taker's.
 */
internal class OfflineLane(
    private val table: InFlightTable,
    private val passes: OfflinePasses,
    private val pass: (now: Nanos, taking: Int) -> Due,
) : LaneWake {
    private sealed interface Turn {
        /** A link's, or the session loop's: no pass runs or starts. */
        object Taken : Turn

        /** No link, nothing to do. */
        object Resting : Turn

        object Passing : Turn

        /** A pass runs, and something came that it may have missed: another follows. */
        object PassingAgain : Turn

        /** A pass runs; the lane is another's when it ends, and [to] is told. */
        class HandingOver(
            val to: LaneWake,
        ) : Turn

        /** A pass threw [why], which whoever takes the lane next throws. */
        class Broke(
            val why: Throwable,
        ) : Turn
    }

    /** Where the passes run. */
    private sealed interface Runner {
        object None : Runner

        class On(
            val clock: Clock,
            val context: CoroutineContext,
            val store: SessionStore,
            /** Ends the session's wait for its next dial, when a pass threw. */
            val broken: LaneWake,
        ) : Runner
    }

    private val turn = AtomicReference<Turn>(Turn.Taken)

    @Volatile
    private var runner: Runner = Runner.None

    // The pass's, or whoever holds the lane's.
    private var shot: OneShot = OneShot.None
    private var armedAt = Due.NEVER

    /** The session runs on a transport with [clock], in [context]. The lane stays the caller's until [open]. */
    fun begin(
        clock: Clock,
        context: CoroutineContext,
        store: SessionStore,
        broken: LaneWake,
    ) = run { runner = Runner.On(clock, context, store, broken) }

    /** The session runs no more. */
    fun finish() = run { runner = Runner.None }

    /** Whoever holds the lane gives it up, no link being up: a pass runs now if there is something to do. */
    fun open() {
        val on = runner
        if (on !is Runner.On || turn.load() !== Turn.Taken) return
        if (passes === OfflinePasses.AsRecorded) return turn.store(Turn.Resting)
        turn.store(Turn.Passing)
        if (on.store === SessionStore.None && !table.waitsOffline() && turn.compareAndSet(Turn.Passing, Turn.Resting)) return
        launch(on)
    }

    /** There is something to do. Any thread. */
    override fun wake() {
        if (passes === OfflinePasses.AsRecorded) return
        while (true) {
            when (turn.load()) {
                Turn.Resting -> {
                    val on = runner
                    if (on !is Runner.On) return
                    if (turn.compareAndSet(Turn.Resting, Turn.Passing)) return launch(on)
                }
                Turn.Passing -> if (turn.compareAndSet(Turn.Passing, Turn.PassingAgain)) return
                else -> return
            }
        }
    }

    /** Takes the lane: returns once no pass runs, and none will. Throws what a pass threw. */
    suspend fun await(): Unit =
        suspendCoroutine { taker ->
            if (take { taker.resume(Unit) }) taker.resume(Unit)
        }

    /**
     * Takes the lane if no pass runs, which is what a pump that waited finds ([Driven.awaitOpen]).
     *
     * @throws OfflinePassRunning when one does.
     */
    fun takeNow() {
        when (turn.load()) {
            is Turn.Passing, is Turn.PassingAgain, is Turn.HandingOver -> throw OfflinePassRunning()
            else -> if (!take(NoOne)) throw OfflinePassRunning()
        }
    }

    /** Throws what a pass threw, if one did. */
    fun rethrow() {
        val seen = turn.load()
        if (seen is Turn.Broke && turn.compareAndSet(seen, Turn.Taken)) throw seen.why
    }

    /** One pass, as a recording has it: at [now], taking [taking] operations. False when the lane is a link's or the session is over. */
    fun replay(
        now: Nanos,
        taking: Int,
    ): Boolean {
        val on = runner
        if (on !is Runner.On || !turn.compareAndSet(Turn.Resting, Turn.Passing)) return false
        try {
            val _ = pass(now, taking)
        } finally {
            turn.store(Turn.Resting)
        }
        return true
    }

    /** Whether the lane is the caller's now; if not, [to] is told when it is. */
    private fun take(to: LaneWake): Boolean {
        while (true) {
            when (val seen = turn.load()) {
                Turn.Taken -> return true
                Turn.Resting ->
                    if (turn.compareAndSet(seen, Turn.Taken)) {
                        disarm()
                        return true
                    }
                Turn.Passing, Turn.PassingAgain, is Turn.HandingOver -> if (turn.compareAndSet(seen, Turn.HandingOver(to))) return false
                is Turn.Broke -> rethrow()
            }
        }
    }

    private fun launch(on: Runner.On) = suspend { run(on) }.startCoroutine(Continuation(on.context) { })

    private fun run(on: Runner.On) {
        while (true) {
            try {
                val now = on.clock.now()
                arm(on, minOf(pass(now, Int.MAX_VALUE).raw, table.earliestDue()), now)
            } catch (e: Throwable) {
                disarm()
                val was = turn.exchange(Turn.Broke(e))
                if (was is Turn.HandingOver) was.to.wake() else on.broken.wake()
                return
            }
            if (over()) return
        }
    }

    /** The pass is done: whether the lane rests or is handed over, or another pass follows. */
    private fun over(): Boolean {
        while (true) {
            when (val seen = turn.load()) {
                Turn.Passing -> if (turn.compareAndSet(seen, Turn.Resting)) return true
                Turn.PassingAgain -> if (turn.compareAndSet(seen, Turn.Passing)) return false
                is Turn.HandingOver -> {
                    disarm()
                    if (turn.compareAndSet(seen, Turn.Taken)) {
                        seen.to.wake()
                        return true
                    }
                }
                Turn.Taken, Turn.Resting, is Turn.Broke -> return true
            }
        }
    }

    /** Keeps one wake for [want]: a new one only when it is earlier than the one kept, none when nothing is due. */
    private fun arm(
        on: Runner.On,
        want: Long,
        now: Nanos,
    ) {
        if (armedAt <= now.raw) armedAt = Due.NEVER
        if (want == Due.NEVER) return disarm()
        if (want >= armedAt) return
        shot.cancel()
        armedAt = want
        shot = on.clock.wakeAt(Nanos(want), on.context, this)
    }

    private fun disarm() {
        shot.cancel()
        shot = OneShot.None
        armedAt = Due.NEVER
    }

    private object NoOne : LaneWake {
        override fun wake() = Unit
    }
}

/** [Driven.opened] was called while an offline pass of the session ran: a pump calls [Driven.awaitOpen] first. */
@ExperimentalSansIoApi
public class OfflinePassRunning : IllegalStateException()
