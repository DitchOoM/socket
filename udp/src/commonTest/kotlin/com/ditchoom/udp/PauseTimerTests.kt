@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.droppableShot
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Resting receivers share one wake of the clock. A clock that counts the wakes it was asked for and still holds makes that exact: the
 * counts are not times, so no machine's speed changes them.
 */
class PauseTimerTests {
    /** A clock that holds time still, and counts its wakes: asked for ([made]) and not yet fired or dropped ([live]). */
    private class CountedWakes(
        private val inner: LinkTestClock,
    ) : Clock {
        val made = AtomicInt(0)
        val live = AtomicInt(0)

        override fun now(): Nanos = inner.now()

        override suspend fun sleepUntil(time: Nanos) = inner.sleepUntil(time)

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            made.addAndFetch(1)
            live.addAndFetch(1)
            val ended = AtomicBoolean(false)
            val ends = { if (ended.compareAndSet(false, true)) live.addAndFetch(-1) }
            val held =
                inner.wakeAt(time, on) {
                    ends()
                    wake.wake()
                }
            return OneShot {
                ends()
                held.cancel()
            }
        }
    }

    private val clock = LinkTestClock()
    private val wakes = CountedWakes(clock)

    // The wake runs where the test moves the clock.
    private val timer = PauseTimer(wakes, Dispatchers.Unconfined)
    private val never = Job()

    private fun TestScope.rest(
        at: Duration,
        closed: Job = never,
    ): Job {
        val resting = launch(start = CoroutineStart.UNDISPATCHED) { timer.restUntil(Nanos(at.inWholeNanoseconds), closed) }
        runCurrent()
        return resting
    }

    private fun TestScope.moveTo(at: Duration) {
        clock.advance(at - clock.now().raw.nanoseconds)
        runCurrent()
    }

    @Test
    fun aThousandReceiversThatRestTogetherHoldOneWakeOfTheClock() =
        runTest {
            val resting = List(1000) { rest(10.milliseconds) }
            assertEquals(1, wakes.made.load(), "one wake asked for 1000 receivers")
            assertEquals(1, wakes.live.load())
            moveTo(10.milliseconds - 1.nanoseconds)
            assertTrue(resting.none { it.isCompleted }, "nobody is let go before the time")
            moveTo(10.milliseconds)
            assertTrue(resting.all { it.isCompleted }, "everybody is let go at the time")
            assertEquals(1, wakes.made.load())
            assertEquals(0, wakes.live.load(), "nothing is left in the clock")
        }

    @Test
    fun theWakeIsAskedAgainForTheNextReceiverOnlyWhenTheEarlierOnesAreGone() =
        runTest {
            val ten = rest(10.milliseconds)
            val twenty = rest(20.milliseconds)
            val thirty = rest(30.milliseconds)
            assertEquals(1, wakes.made.load())
            moveTo(10.milliseconds)
            assertTrue(ten.isCompleted)
            assertFalse(twenty.isCompleted)
            assertEquals(2, wakes.made.load())
            assertEquals(1, wakes.live.load())
            moveTo(20.milliseconds)
            assertTrue(twenty.isCompleted)
            assertFalse(thirty.isCompleted)
            assertEquals(3, wakes.made.load())
            assertEquals(1, wakes.live.load())
            moveTo(30.milliseconds)
            assertTrue(thirty.isCompleted)
            assertEquals(0, wakes.live.load())
        }

    @Test
    fun aReceiverThatIsDueEarlierReplacesTheWake() =
        runTest {
            val thirty = rest(30.milliseconds)
            val ten = rest(10.milliseconds)
            assertEquals(2, wakes.made.load())
            assertEquals(1, wakes.live.load(), "the wake for 30 ms was dropped")
            moveTo(10.milliseconds)
            assertTrue(ten.isCompleted)
            assertFalse(thirty.isCompleted)
            assertEquals(1, wakes.live.load(), "the one that is left is asked for")
            moveTo(30.milliseconds)
            assertTrue(thirty.isCompleted)
            assertEquals(0, wakes.live.load())
        }

    @Test
    fun aCloseEndsTheRestOfItsReceiverAtOnceAndTheLastOneOutDropsTheWake() =
        runTest {
            val closed = Job()
            val one = rest(10.milliseconds, closed)
            val other = rest(10.milliseconds)
            closed.complete()
            runCurrent()
            assertTrue(one.isCompleted, "the clock did not move")
            assertFalse(other.isCompleted)
            assertEquals(1, wakes.live.load(), "another still waits for it")
            other.cancel()
            runCurrent()
            assertEquals(0, wakes.live.load(), "the last receiver out drops the wake")
        }

    @Test
    fun aTimeThatHasPassedWaitsForNothingAndAsksForNothing() =
        runTest {
            moveTo(5.milliseconds)
            val resting = rest(5.milliseconds)
            assertTrue(resting.isCompleted)
            assertEquals(0, wakes.made.load())
        }

    /** A dispatcher that can be closed: from then on it runs nothing, as a closed single-thread dispatcher does. */
    private class ClosableDispatcher : CoroutineDispatcher() {
        val closed = AtomicBoolean(false)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (!closed.load()) block.run()
        }
    }

    /** The timer serves every receiver, so the end of the dispatcher of one of them, here the first that rested, changes nothing for the others. */
    @Test
    fun aReceiverIsLetGoAlthoughTheDispatcherOfTheFirstOneIsClosed() =
        runTest {
            val held = LinkTestClock()
            val clocks =
                object : Clock by held {
                    override fun wakeAt(
                        time: Nanos,
                        on: CoroutineContext,
                        wake: LaneWake,
                    ): OneShot = held.droppableShot(time, on, wake)
                }
            val shared = PauseTimer(clocks)
            val ends = ClosableDispatcher()
            val closed = Job()
            val first = launch(ends) { shared.restUntil(Nanos(10), closed) }
            val second = launch(start = CoroutineStart.UNDISPATCHED) { shared.restUntil(Nanos(20), never) }
            closed.complete()
            first.join()
            ends.closed.store(true)
            // The timer's own work runs beside this test: it sleeps on the held clock before the time moves.
            withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { held.awaitSleeperUntil(10.nanoseconds) } }
            held.advance(20.nanoseconds)
            withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { second.join() } }
        }

    private companion object {
        /** Not a time the test measures: how long a test that would hang waits before it is red. */
        val HANG_GUARD = 10.seconds
    }

    @Test
    fun receiversOfTheSameClocksShareTheTimerAndEachKeepsItsOwnPause() =
        runTest {
            val clocks = Clocks(wakes, Clocks.System.wall)
            val reads = List(50) { FailedReads(clocks, timer) }
            val resting = reads.map { launch(start = CoroutineStart.UNDISPATCHED) { it.rest(DatagramRefusal.NotNow.NoBuffers) } }
            runCurrent()
            assertEquals(1, wakes.made.load(), "50 receivers whose reads failed, one wake")
            moveTo(10.milliseconds)
            assertTrue(resting.all { it.isCompleted })
            assertEquals(0, wakes.live.load())
        }
}
