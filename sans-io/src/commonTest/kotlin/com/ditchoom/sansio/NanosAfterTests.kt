@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class NanosAfterTests {
    @Test
    fun aFiniteWaitIsAdded() = assertEquals(1_000_000_005L, Nanos(5).after(1.seconds).raw)

    @Test
    fun anInfiniteWaitIsTheLatestReadingAtAnyTime() {
        for (now in listOf(0L, 1L, 1_000L, Long.MAX_VALUE / 2, Long.MAX_VALUE)) {
            assertEquals(Long.MAX_VALUE, Nanos(now).after(Duration.INFINITE).raw, "now $now")
        }
    }

    @Test
    fun aSumPastTheLatestReadingIsHeldThere() = assertEquals(Long.MAX_VALUE, Nanos(Long.MAX_VALUE - 1).after(10.seconds).raw)
}
