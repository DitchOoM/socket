package com.ditchoom.tcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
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
            assertTrue(tookRealTime(waited, WAIT), "the body's delay of $WAIT took $waited: its time was skipped")
        }

    /** The same measure over `runTest`'s virtual time, which skips the delay: it must not pass. */
    @Test
    fun aDelayThatSkippedItsTimeFailsTheMeasure() =
        runTest {
            val start = TimeSource.Monotonic.markNow()
            delay(WAIT)
            val waited = start.elapsedNow()
            assertFalse(tookRealTime(waited, WAIT), "a delay of $WAIT that took $waited was skipped, and passed")
        }

    private companion object {
        val WAIT = 20.milliseconds

        /**
         * Timers run on the platform's clock, not the one that measures them: Node schedules them on libuv's loop clock, in
         * whole milliseconds, so a 20 ms timer can fire at 19.58 ms by a high-resolution clock. A delay skipped is ~0, so one
         * millisecond of slack still tells the two apart.
         */
        val TIMER_GRANULARITY = 1.milliseconds

        fun tookRealTime(
            waited: Duration,
            delay: Duration,
        ): Boolean = waited >= delay - TIMER_GRANULARITY
    }
}
