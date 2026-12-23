@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every lend and every end of a call asks the client's age clock: with the system's calendar beside it too, that allocates nothing. */
class AgeClockAllocationTest {
    private class Stepped : Clock {
        var at = 0L

        override fun now(): Nanos = Nanos(at)

        override suspend fun sleepUntil(time: Nanos) = error("nobody sleeps")
    }

    @Test
    fun aLookAtTheSystemsCalendarAllocatesNothing() {
        val clock = Stepped()
        val ages = AgeClock(clock, Calendar.Is(kotlin.time.Clock.System))
        var last = 0L

        // Further apart than a look is held back for, so each one reads the calendar.
        fun looks() =
            repeat(PER_ROUND) {
                clock.at += 20_000_000
                last = ages.now().raw
            }
        repeat(WARM_UP) { looks() }
        val best = AllocationWindows.smallestOf(ROUNDS) { looks() }
        assertEquals(0L, best, "$PER_ROUND looks ($last)")
    }

    private companion object {
        const val WARM_UP = 30
        const val ROUNDS = 8
        const val PER_ROUND = 2_000
    }
}
