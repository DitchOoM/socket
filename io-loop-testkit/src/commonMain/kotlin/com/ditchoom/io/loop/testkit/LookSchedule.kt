@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.LookClock
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/**
 * The time of the looks at a loop, moved by the test alone: a look runs inside [pass], on the thread that calls it. Any thread may ask for one.
 */
class LookSchedule : Clock {
    private class Due(
        val at: Long,
        val wake: LaneWake,
    )

    private val time = AtomicLong(0L)
    private val asked = AtomicReference<List<Due>>(emptyList())

    /** What a loop is given. */
    val looks: LookClock = LookClock(this)

    /** When the looks that are asked for come, earliest first. */
    val waiting: List<Long> get() = asked.load().map { it.at }.sorted()

    override fun now(): Nanos = Nanos(time.load())

    override suspend fun sleepUntil(time: Nanos) = throw UnsupportedOperationException("a look is a wake, not a sleep")

    override fun wakeAt(
        time: Nanos,
        on: kotlin.coroutines.CoroutineContext,
        wake: LaneWake,
    ): OneShot {
        val due = Due(time.raw, wake)
        change { it + due }
        return OneShot { change { it - due } }
    }

    private inline fun change(by: (List<Due>) -> List<Due>) {
        while (true) {
            val seen = asked.load()
            if (asked.compareAndSet(seen, by(seen))) return
        }
    }

    /** [nanos] go by, and every look that falls due on the way comes at its time. */
    fun pass(nanos: Long) {
        val end = time.load() + nanos
        while (true) {
            val next = asked.load().filter { it.at <= end }.minByOrNull { it.at } ?: break
            time.store(maxOf(time.load(), next.at))
            change { it - next }
            next.wake.wake()
        }
        time.store(end)
    }

    /** The whole machine stands still for [nanos]: the looks that fell due meanwhile come at its end. */
    fun standStill(nanos: Long) {
        time.store(time.load() + nanos)
        pass(0L)
    }
}
