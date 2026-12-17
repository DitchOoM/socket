package com.ditchoom.tcp.internal.seat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Which due a read wait is named: its own, whatever read came before it. No clock, no timing. */
class DueOfWaitTest {
    private val ms = 1_000_000L

    @Test
    fun aShortReadAfterALongOneIsDueAtItsOwnTime() {
        // The handshake's last read waited up to the connect timeout; the first read the caller makes asks for 500 ms.
        val handshake = dueOfWait(last = 0, now = 100 * ms, timeout = 15.seconds)
        val read = dueOfWait(last = handshake, now = 120 * ms, timeout = 500.milliseconds)
        assertEquals(620 * ms, read)
    }

    @Test
    fun aWaitIsNeverNamedLikeTheOneBeforeIt() {
        val first = dueOfWait(last = 0, now = 100 * ms, timeout = 500.milliseconds)
        val second = dueOfWait(last = first, now = 100 * ms, timeout = 500.milliseconds)
        assertNotEquals(first, second)
        assertEquals(first + 1, second)
    }

    @Test
    fun aNegativeTimeoutIsDueNow() {
        assertEquals(7 * ms, dueOfWait(last = 0, now = 7 * ms, timeout = (-3).seconds))
    }
}
