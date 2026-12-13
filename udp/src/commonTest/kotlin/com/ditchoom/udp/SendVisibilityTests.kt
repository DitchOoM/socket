package com.ditchoom.udp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * "A send either delivers or reports" on the real sockets of every platform. See
 * [assertSendNeverSilentlyDrops] for the invariant and why it is a consumer correctness issue; only the
 * runner is per-platform.
 */
class SendVisibilityTests {
    @Test
    fun sendNeverSilentlyDrops() =
        runTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withTimeout(60_000) { assertSendNeverSilentlyDrops(this, hostLoopback) }
            }
        }

    @Test
    fun oversizedSendReportsTooLarge() =
        runTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withTimeout(60_000) { assertOversizedSendReportsTooLarge(this) }
            }
        }

    @Test
    fun closeWithParkedReceiveYieldsClosed() =
        runTest(timeout = 3.minutes) {
            withContext(Dispatchers.Default) {
                withTimeout(60_000) { assertCloseWithParkedReceiveYieldsClosed(this) }
            }
        }
}
