@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a block on the setup lane makes is freed exactly once, by the side each order leaves it to: the block itself when
 * the caller left and its cancellation reaches the block's next suspension, the hand's release when the caller left and
 * the block returns without suspending again, the caller when the result landed first, and the hand's release when the
 * caller's bound passed first. Each order is forced by hand-offs: the block blocks the lane until the caller has left,
 * and a caller's bound is counted on a virtual clock that passes only when the test says.
 */
class SetupLaneReleaseTests {
    @Test
    fun aBlockWhoseCallerLeftFreesWhatItMadeAtItsNextSuspension() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            callerLeavesWhileHeld(Duration.INFINITE, made) {
                val result = Made().also(made::add)
                try {
                    // The caller's cancellation reached the block while it was held: it raises here.
                    yield()
                    result
                } catch (left: Throwable) {
                    result.free(Freer.Block)
                    throw left
                }
            }
            assertFreedOnceBy(Freer.Block, made, "step CallerCancelledThenBlockSuspended")
        }

    @Test
    fun aBlockWhoseCallerLeftAndThatReturnsWithoutSuspendingIsReleasedByTheHand() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            callerLeavesWhileHeld(Duration.INFINITE, made) { Made().also(made::add) }
            assertFreedOnceBy(Freer.HandRelease, made, "step CallerCancelledThenBlockReturned")
        }

    @Test
    fun aBlockWhoseCallersBoundPassedIsReleasedByTheHand() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            callerLeavesWhileHeld(1.milliseconds, made) { Made().also(made::add) }
            assertFreedOnceBy(Freer.HandRelease, made, "step CallerBoundPassedThenBlockReturned")
        }

    /**
     * The other order, met on CI run 47853829894: the caller's bound passed before the lane took its block (the caller
     * resumed 1.1 ms after handing over). The caller is told its block was still queued, and the block, cancelled
     * before its turn, never runs, so nothing is made to free. Forced here: another block holds the lane meanwhile.
     */
    @Test
    fun aBoundThatPassesBeforeTheLaneTakesTheBlockIsAnsweredQueuedAndTheBlockNeverRuns() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            val bounds = TestCoroutineScheduler()
            whileTheLaneIsBusy {
                val caller =
                    launch(StandardTestDispatcher(bounds), start = CoroutineStart.UNDISPATCHED) {
                        val answer = OnSetupLane.within(Until.after(1.milliseconds, Clocks.System), release) { Made().also(made::add) }
                        val late = assertIs<LaneAnswer.Late>(answer, "step BoundPassedWhileQueued: the caller's answer")
                        assertIs<QuicPreSendHold.SetupQueued>(late.held, "step BoundPassedWhileQueued: what of the lane held the caller")
                    }
                bounds.advanceUntilIdle()
                caller.join()
            }
            withTimeout(HANG_GUARD) { OnSetupLane.handedEnded() }
            assertEquals(emptyList(), made.toList(), "step BoundPassedWhileQueued: a block cancelled before its turn made nothing")
        }

    /**
     * A bound is counted on the clock the caller's deadline reads, not on the machine's: with a caller's clock that moves
     * only when told, a caller queued behind a busy lane waits exactly until that clock passes its bound, however much real
     * time passes meanwhile, and is then told its block was still queued. The caller is started to its first suspension,
     * so its wait is armed before the clock moves.
     */
    @Test
    fun aBoundIsCountedOnTheCallersClockSoAQueuedCallerLeavesWhenThatClockPassesIt() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            val clock = HandClock()
            whileTheLaneIsBusy {
                val answered = CompletableDeferred<LaneAnswer<Made>>()
                val caller =
                    launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        answered.complete(OnSetupLane.within(Until.after(1.hours, clock.clocks()), release) { Made().also(made::add) })
                    }
                assertEquals(1, clock.sleeping(), "step BoundArmed: the caller's wait sleeps on the caller's clock")
                assertTrue(!answered.isCompleted, "step BoundArmed: the caller still waits, the clock has not moved")
                clock.advance(1.hours)
                val late = assertIs<LaneAnswer.Late>(withTimeout(HANG_GUARD) { answered.await() }, "step BoundPassed: the caller's answer")
                assertIs<QuicPreSendHold.SetupQueued>(late.held, "step BoundPassed: what of the lane held the caller")
                caller.join()
            }
            withTimeout(HANG_GUARD) { OnSetupLane.handedEnded() }
            assertEquals(emptyList(), made.toList(), "step BoundPassed: a block cancelled before its turn made nothing")
        }

    /** Runs [body] while another block holds the lane; the lane is let go once [body] returned. */
    private suspend fun CoroutineScope.whileTheLaneIsBusy(body: suspend () -> Unit) {
        val busy = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val holder =
            launch(Dispatchers.IO) {
                OnSetupLane.run {
                    busy.countDown()
                    letGo.await()
                }
            }
        try {
            assertTrue(busy.await(HANG_GUARD.inWholeSeconds, TimeUnit.SECONDS), "the other block holds the lane")
            body()
        } finally {
            letGo.countDown()
            holder.join()
        }
    }

    @Test
    fun aResultThatLandedBeforeItsCallerStoppedWaitingIsTheCallers() =
        recordedBlocking {
            val made = ConcurrentLinkedQueue<Made>()
            val answer = OnSetupLane.within(Until.after(Duration.INFINITE, Clocks.System), release) { Made().also(made::add) }
            assertIs<LaneAnswer.Done<Made>>(answer, "step BlockLandedThenCallerClosed: the caller's answer").value.free(Freer.Caller)
            withTimeout(HANG_GUARD) { OnSetupLane.handedEnded() }
            assertFreedOnceBy(Freer.Caller, made, "step BlockLandedThenCallerClosed")
        }

    /**
     * Runs [block] on the lane for a caller waiting at most [bound], holding the lane until the caller left: cancelled
     * when [bound] is infinite, else answered late. A finite [bound] is counted on a virtual clock that passes only once
     * the lane took the block, so the order is forced, not raced. Returns once the lane ended the block, its release
     * included.
     */
    private suspend fun CoroutineScope.callerLeavesWhileHeld(
        bound: Duration,
        made: ConcurrentLinkedQueue<Made>,
        block: suspend () -> Made,
    ) {
        val onLane = CompletableDeferred<Unit>()
        // Blocks the lane, not suspends: the block cannot go on until the caller left.
        val held = CountDownLatch(1)
        val bounds = TestCoroutineScheduler()
        val callerContext = if (bound == Duration.INFINITE) Dispatchers.IO else StandardTestDispatcher(bounds)
        try {
            val caller =
                launch(callerContext, start = CoroutineStart.UNDISPATCHED) {
                    val answer =
                        OnSetupLane.within(Until.after(bound, Clocks.System), release) {
                            onLane.complete(Unit)
                            held.await()
                            block()
                        }
                    val late = assertIs<LaneAnswer.Late>(answer, "step CallerBoundPassed: the caller's answer while the lane was held")
                    // The lane had taken the block, which held it: the caller was in its own setup, not queued.
                    assertIs<QuicPreSendHold.InSetup>(late.held, "step CallerBoundPassed: what of the lane held the caller")
                }
            withTimeout(HANG_GUARD) { onLane.await() }
            if (bound == Duration.INFINITE) {
                caller.cancelAndJoin()
            } else {
                // The lane took the block: only now does the caller's bound pass.
                bounds.advanceUntilIdle()
                caller.join()
            }
            assertEquals(emptyList(), made.toList(), "step CallerLeft: the held block made nothing yet")
            held.countDown()
            withTimeout(HANG_GUARD) { OnSetupLane.handedEnded() }
        } finally {
            held.countDown()
        }
    }

    private fun assertFreedOnceBy(
        expected: Freer,
        made: ConcurrentLinkedQueue<Made>,
        step: String,
    ) {
        assertEquals(1, made.size, "$step: the block made one result")
        assertEquals(listOf(expected), made.single().freers.toList(), "$step: who freed the block's result, in order")
    }

    /** Who freed a block's result. */
    enum class Freer { Block, HandRelease, Caller }

    /** A block's result, which keeps who freed it. */
    class Made {
        val freers = ConcurrentLinkedQueue<Freer>()

        fun free(by: Freer) {
            freers.add(by)
        }
    }

    private companion object {
        val release: (Made) -> Unit = { it.free(Freer.HandRelease) }
        val HANG_GUARD = 20.seconds
    }
}
