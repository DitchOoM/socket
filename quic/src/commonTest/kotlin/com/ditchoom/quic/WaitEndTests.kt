@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A wait has one end, however often what is left of it is asked. */
class WaitEndTests {
    private class At(
        var nanos: Long,
    ) : Clock {
        override fun now(): Nanos = Nanos(nanos)

        override suspend fun sleepUntil(time: Nanos) = throw UnsupportedOperationException("nothing here waits")
    }

    @Test
    fun whatIsLeftFallsWithTheClockAndIsNothingOnceItIsOver() {
        for (start in listOf(-5L, 0L, 1_000_000_007L)) {
            val clock = At(start)
            val until = WaitEnd.of(3.seconds, clock)
            assertEquals(3.seconds, until.left(clock))
            clock.nanos += 1.seconds.inWholeNanoseconds
            assertEquals(2.seconds, until.left(clock))
            clock.nanos += 2.seconds.inWholeNanoseconds - 1
            assertEquals(1.nanoseconds, until.left(clock))
            clock.nanos += 1
            assertEquals(Duration.ZERO, until.left(clock))
            clock.nanos += 1.days.inWholeNanoseconds
            assertEquals(Duration.ZERO, until.left(clock))
        }
    }

    @Test
    fun aWaitWithoutAnEndAndOnePastTheClocksRangeAreNeverOver() {
        val clock = At(1_000)
        assertEquals(WaitEnd.Never, WaitEnd.of(Duration.INFINITE, clock))
        assertEquals(WaitEnd.Never, WaitEnd.of(1_000_000.days, clock))
        assertEquals(Duration.INFINITE, WaitEnd.Never.left(clock))
    }

    @Test
    fun aWaitOfNothingIsOverAtOnce() {
        val clock = At(1_000)
        assertEquals(Duration.ZERO, WaitEnd.of(Duration.ZERO, clock).left(clock))
    }
}
