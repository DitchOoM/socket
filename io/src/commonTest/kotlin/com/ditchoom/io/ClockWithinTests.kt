@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [within] on a clock that moves only when the test moves it: the budget is that clock's, never the dispatcher's. */
class ClockWithinTests {
    private class Hand : Clock {
        var time = 0L
        private val sleepers = ArrayList<Pair<Long, Continuation<Unit>>>()

        override fun now(): Nanos = Nanos(time)

        override suspend fun sleepUntil(time: Nanos) {
            if (time.raw > this.time) suspendCoroutine { sleepers += time.raw to it }
        }

        fun sleeperCount() = sleepers.size

        fun advance(by: Long) {
            time += by
            val due = sleepers.filter { it.first <= time }
            sleepers.removeAll(due)
            due.forEach { it.second.resume(Unit) }
        }
    }

    @Test
    fun aBudgetElapsesWhenTheClockGetsThereAndNotBefore() =
        runTest {
            val clock = Hand()
            val ran = async(start = CoroutineStart.UNDISPATCHED) { clock.within(5.seconds, { "elapsed" }) { awaitCancellation() } }
            clock.advance(4_999_999_999L)
            assertTrue(ran.isActive, "the clock is a nanosecond short")
            clock.advance(1L)
            assertEquals("elapsed", ran.await())
        }

    @Test
    fun anAnswerInTime_AndANullAnswer_AreTheBlocksNotTheBudgets() =
        runTest {
            val clock = Hand()
            assertEquals(7, clock.within(5.seconds, { -1 }) { 7 })
            assertNull(clock.within<String?>(5.seconds, { "elapsed" }) { null })
            assertEquals("elapsed", Hand().within<String?>(0.seconds, { "elapsed" }) { awaitCancellation() })
        }

    @Test
    fun theCallersOwnCancelIsNeverTakenForAnElapsedBudget() =
        runTest {
            val clock = Hand()
            val started = CompletableDeferred<Unit>()
            val call =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    clock.within(5.seconds, { error("not elapsed") }) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            // The caller's cancel and the budget's ring in the same moment (no turn between): the caller's wins, it is never "elapsed".
            call.cancel()
            clock.advance(10_000_000_000L)
            call.join()
            assertTrue(call.isCancelled)
        }

    /** A clock whose timer rings from where the test says: [ringsOnDrop] rings it as the call lets go of it. */
    private class Ringing(
        private val ringsOnDrop: Boolean,
    ) : Clock {
        lateinit var ring: LaneWake

        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            ring = wake
            return OneShot { if (ringsOnDrop) wake.wake() }
        }
    }

    @Test
    fun anAnswerThatIsInBeforeTheBudgetRingsWinsEvenIfTheRingComesBeforeTheCallIsOver() =
        runTest {
            val clock = Ringing(ringsOnDrop = true)
            assertEquals("answer", clock.within(5.seconds, { "elapsed" }) { "answer" })
        }

    @Test
    fun aBudgetThatRangBeforeTheAnswerWinsEvenForABlockThatThenReturns() =
        runTest {
            val clock = Ringing(ringsOnDrop = false)
            assertEquals(
                "elapsed",
                clock.within(5.seconds, { "elapsed" }) {
                    clock.ring.wake()
                    "answer"
                },
            )
        }

    @Test
    fun anInfiniteBudgetArmsNothing() =
        runTest {
            val clock = Hand()
            assertEquals(5, clock.within(kotlin.time.Duration.INFINITE, { -1 }) { 5 })
            assertNull(clock.within<String?>(kotlin.time.Duration.INFINITE, { "elapsed" }) { null })
            assertEquals(0, clock.sleeperCount(), "an infinite budget armed a timer")
        }

    @Test
    fun anElapsedBudgetCanThrowWhateverTheCallerSays() =
        runTest {
            val clock = Hand()
            var thrown: IllegalStateException? = null
            val ran =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        clock.within(1.seconds, { throw IllegalStateException("late") }) { awaitCancellation() }
                    } catch (e: IllegalStateException) {
                        thrown = e
                    }
                }
            clock.advance(1_000_000_000L)
            ran.join()
            assertEquals("late", thrown?.message)
        }

    @Test
    fun theProcessClockElapsesOnTheDispatchersTimerSoARunTestSkipsItsWait() =
        runTest {
            assertEquals("elapsed", MonotonicClock.within(60.seconds, { "elapsed" }) { awaitCancellation() })
            assertEquals(3, MonotonicClock.within(60.seconds, { -1 }) { 3 })
            assertNull(MonotonicClock.within<String?>(60.seconds, { "elapsed" }) { null })
        }

    @Test
    fun anInnerTimeoutOfTheBlockIsTheBlocksOwnAndPropagates() =
        runTest {
            val clock = Hand()
            assertFailsWith<CancellationException> {
                clock.within(
                    5.seconds,
                    { "elapsed" },
                ) { throw CancellationException("the block's own") }
            }
        }
}
