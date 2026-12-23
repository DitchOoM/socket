@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A caller without a thread of its own (`Dispatchers.Unconfined`) goes on where its operation completes: on the loop's thread. What it
 * does there and what waits for the loop would wait for itself.
 */
class IoUringInlineCallerTests {
    private suspend fun released(life: PollerState) = withTimeout(10.seconds) { assertIs<PollerState.Running>(life).ended.await() }

    @Test
    fun theLastSocketClosedOnTheLoopsThreadLetsTheRingGo() =
        runBlocking {
            IoUringManager.cleanup()
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val seat = IoUringManager.onSocketOpened()
            val life =
                onTheLoopsThread {
                    IoUringManager.engine.pollerState.also { seat.close() }
                }
            released(life)
            assertEquals(0, IoUringManager.liveRings)
        }

    @Test
    fun aStopAskedForOnTheLoopsThreadEndsTheLoop() =
        runBlocking {
            IoUringManager.cleanup()
            val life = onTheLoopsThread { IoUringManager.engine.pollerState.also { IoUringManager.cleanup() } }
            released(life)
            assertEquals(0, IoUringManager.liveRings)
        }

    @Test
    fun aFailureReportMadeOnTheLoopsThreadSaysThatItCannotAskTheLoop() =
        runBlocking {
            IoUringManager.cleanup()
            val report = onTheLoopsThread { IoUringManager.diagnosticSnapshot() }
            assertTrue("asked on the loop's own thread" in report, report)
            IoUringManager.cleanup()
        }
}
