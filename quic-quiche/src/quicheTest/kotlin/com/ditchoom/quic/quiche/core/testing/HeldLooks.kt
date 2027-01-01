@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlin.coroutines.CoroutineContext

/**
 * When a loop without a thread is looked at from outside: never, as its test's own time is no measure of the loop's, unless the test says so
 * with [look]. On the test's one thread.
 */
internal class HeldLooks : Clock {
    private var now = 0L
    private val asked = ArrayList<Pair<Long, LaneWake>>()

    override fun now(): Nanos = Nanos(now)

    override suspend fun sleepUntil(time: Nanos) = throw UnsupportedOperationException("a look is a wake")

    override fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot {
        val one = time.raw to wake
        asked += one
        return OneShot { asked -= one }
    }

    /** Time goes on to the next look that is asked for, and it comes. */
    fun look() {
        val next = asked.minByOrNull { it.first } ?: return
        asked -= next
        now = maxOf(now, next.first)
        next.second.wake()
    }
}
