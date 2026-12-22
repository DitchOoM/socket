@file:OptIn(ExperimentalSansIoApi::class, kotlin.time.ExperimentalTime::class)

package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class TimeBridgeTests {
    @Test
    fun aReadingRoundTripsAndKeepsItsDifferences() {
        for (raw in longArrayOf(
            0L,
            1L,
            999_999_999L,
            5_000_000_000L,
            86_400_000_000_000L,
        )) {
            assertEquals(Nanos(raw), Nanos(raw).toInstant().toNanos())
        }
        assertEquals(250.milliseconds, Nanos(1_250_000_000L).toInstant() - Nanos(1_000_000_000L).toInstant())
    }

    @Test
    fun theSystemSourceDrawsAndFills() {
        val a = RandomSource.System.nextInt()
        val b = (0 until 8).map { RandomSource.System.nextInt() }
        assertTrue(b.toSet().size > 1, "eight secure draws are not all equal: $a $b")
    }
}
