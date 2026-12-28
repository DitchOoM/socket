package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.sansio.Redial
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * A [Clock] that moves only when the test moves it. One clock moves a machine's timers, a reconnect backoff and every
 * deadline together. Starts at zero, or at [start]: a replay starts at the recorded time, because a reconnect's jitter is
 * computed from it. Confined to the test's thread.
 */
public class VirtualClock(
    start: Nanos,
) : Clock {
    /** A clock that starts at zero. */
    public constructor() : this(Nanos(0))

    private var time: Long = start.raw
    private val sleepers = ArrayList<Sleeper>()

    private class Sleeper(
        val until: Long,
        val continuation: Continuation<Unit>,
    )

    override fun now(): Nanos = Nanos(time)

    /** Moves the clock forward by [nanos] and resumes every sleeper whose time has come. */
    public fun advance(nanos: Long) {
        advanceTo(Nanos(time + nanos))
    }

    /** Moves the clock to [to] (never backwards) and resumes every sleeper whose time has come, earliest first. */
    public fun advanceTo(to: Nanos) {
        if (to.raw > time) time = to.raw
        while (true) {
            val due = sleepers.filter { it.until <= time }.minByOrNull { it.until }
            val shot = shots.filter { it.at <= time }.minByOrNull { it.at }
            when {
                shot != null && (due == null || shot.at < due.until) -> {
                    shots.remove(shot)
                    shot.wake.wake()
                }
                due != null -> {
                    sleepers.remove(due)
                    due.continuation.resume(Unit)
                }
                else -> return
            }
        }
    }

    /** The wakes asked for and not yet made, earliest first: what a test that expects no timer looks at. */
    public val wakesKept: List<Nanos> get() = shots.map { Nanos(it.at) }.sortedBy { it.raw }

    /** When each coroutine that sleeps on this clock wakes, earliest first: with [wakesKept], every timer there is. */
    public val sleepsKept: List<Nanos> get() = sleepers.map { Nanos(it.until) }.sortedBy { it.raw }

    private val shots = ArrayList<Shot>()

    private inner class Shot(
        val at: Long,
        val wake: LaneWake,
    ) : OneShot {
        override fun cancel() {
            shots.remove(this)
        }
    }

    // What an explorer of orders does by itself: the time moves without waking anybody, and each timer that is due goes off alone.

    /** Moves the clock to [to] (never backwards) and wakes nobody: what is due by then waits for [fire]. */
    internal fun moveTo(to: Nanos) {
        if (to.raw > time) time = to.raw
    }

    /** When each timer goes off, a sleeping coroutine's or a wake asked for, in the order they were asked for. */
    internal fun timersKept(): List<Nanos> = shots.map { Nanos(it.at) } + sleepers.map { Nanos(it.until) }

    /** Lets the timer at [index] of [timersKept] go off, and no other. */
    internal fun fire(index: Int) {
        if (index < shots.size) {
            shots.removeAt(index).wake.wake()
        } else {
            sleepers.removeAt(index - shots.size).continuation.resume(Unit)
        }
    }

    override fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot = Shot(time.raw, wake).also { shots.add(it) }

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time) return
        suspendCoroutine { sleepers.add(Sleeper(time.raw, it)) }
    }

    /** Returns once the clock reaches [time], or at once when [redial] rings first (a hint, or the session closing). */
    public suspend fun sleepUntil(
        time: Nanos,
        redial: Redial,
    ) {
        if (time.raw <= this.time) return
        suspendCoroutine { continuation ->
            val sleeper = Sleeper(time.raw, continuation)
            sleepers.add(sleeper)
            val armed =
                redial.arm(
                    LaneWake {
                        // Gone already when the clock got there first.
                        if (sleepers.remove(sleeper)) continuation.resume(Unit)
                    },
                )
            if (!armed && sleepers.remove(sleeper)) continuation.resume(Unit)
        }
        redial.disarm()
    }
}
