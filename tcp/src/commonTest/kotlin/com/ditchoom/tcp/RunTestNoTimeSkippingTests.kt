package com.ditchoom.tcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * [runTestNoTimeSkipping] on every target: its body runs on real time, and the test waits for it. The wasmJs actual once
 * ran the body under `runTest` (virtual time) and dropped its promise, so a body that failed passed, and its rejection
 * crashed Node in a later test (CI: `NowWriteTests`, after a `SocketTransportTests` body timed out on virtual time).
 *
 * What skips a delay is a test dispatcher with a scheduler that advances its own time, so that is what the body must not have:
 * no clock reading decides this, and the same check, run in `runTest`, finds the scheduler (the check can fail).
 */
class RunTestNoTimeSkippingTests {
    @Test
    fun theBodyRunsOnNoTestSchedulerSoItsDelaysTakeRealTime() =
        runTestNoTimeSkipping {
            assertNull(coroutineContext[TestCoroutineScheduler], "the body runs under a test scheduler: its delays are skipped")
            assertFalse(
                coroutineContext[ContinuationInterceptor] is TestDispatcher,
                "the body runs on a test dispatcher: its delays are skipped",
            )
            delay(WAIT)
        }

    /** The same check over `runTest`, which skips delays: it finds what it looks for. */
    @Test
    fun theCheckSeesATestBodyThatSkipsItsTime() =
        runTest {
            assertTrue(coroutineContext[TestCoroutineScheduler] != null, "runTest's body has a test scheduler")
            assertTrue(coroutineContext[ContinuationInterceptor] is TestDispatcher, "runTest's body is on a test dispatcher")
            delay(WAIT)
        }

    private companion object {
        val WAIT = 20.milliseconds
    }
}
