package com.ditchoom.socket.tcp

import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * [runTestNoTimeSkipping] on every target: its body runs on real time, and the test waits for it. The wasmJs actual once
 * ran the body under `runTest` (virtual time) and dropped its promise, so a body that failed passed, and its rejection
 * crashed Node in a later test (CI: `NowWriteTests`, after a `SocketTransportTests` body timed out on virtual time).
 */
class RunTestNoTimeSkippingTests {
    @Test
    fun aDelayInTheBodyTakesRealTime() =
        runTestNoTimeSkipping {
            val start = TimeSource.Monotonic.markNow()
            delay(WAIT)
            val waited = start.elapsedNow()
            assertTrue(waited >= WAIT, "the body's delay of $WAIT took $waited: its time was skipped")
        }

    private companion object {
        val WAIT = 20.milliseconds
    }
}
