package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * A [Clock] that moves only when the test moves it. One clock moves a machine's timers, a reconnect backoff and every
 * deadline together. Starts at zero. Confined to the test's thread.
 */
public class VirtualClock : Clock {
    private var time: Long = 0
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
            val due = sleepers.filter { it.until <= time }.minByOrNull { it.until } ?: return
            sleepers.remove(due)
            due.continuation.resume(Unit)
        }
    }

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw <= this.time) return
        suspendCoroutine { sleepers.add(Sleeper(time.raw, it)) }
    }
}
