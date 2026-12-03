package com.ditchoom.socket.testkit.walk

import com.ditchoom.socket.testkit.echo.DeviceSignals
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The probes' reconnect wait, on virtual time: 3 s doubling to 60 s while attempts die young, and
 * every 200 ms for the 5 s after any change of the device's network, after which the ladder starts
 * again from 3 s.
 */
class ReconnectBackoffTests {
    private val device = DeviceSignals()
    private val young = 10.milliseconds

    private fun TestScope.backoff() = ReconnectBackoff(device, clock = { now() })

    private fun TestScope.now(): Duration = testScheduler.currentTime.milliseconds

    private fun ReconnectBackoff.delays(
        lived: Duration,
        times: Int,
    ): List<Duration> = List(times) { next(lived).delay }

    @Test
    fun attemptsThatDieYoungDoubleTheWaitFromThreeSecondsToSixty() =
        runTest {
            val backoff = backoff()
            assertEquals(listOf(3, 6, 12, 24, 48, 60, 60).map { it.seconds }, backoff.delays(young, 7))
        }

    @Test
    fun anAttemptThatLivedStartsTheLadderAgainFromThreeSeconds() =
        runTest {
            val backoff = backoff()
            backoff.delays(young, 3)
            assertEquals(3.seconds, backoff.next(lived = 40.seconds).delay)
            assertEquals(6.seconds, backoff.next(young).delay)
        }

    @Test
    fun theSlowWaitKeepsTheLineTheAnalyzerReads() =
        runTest {
            val wait = backoff().next(lived = 120.milliseconds)
            assertEquals("RECONNECTING in 3s (last attempt lived 120ms)", wait.line)
        }

    /** The ladder at 12 s when the route comes back: the next attempt is 200 ms off, not 12 s. */
    @Test
    fun aNetworkChangeRetriesEveryTwoHundredMillisecondsForFiveSecondsThenTheLadderRestartsAtThree() =
        runTest {
            val backoff = backoff()
            backoff.delays(young, 3)
            device.networkChanged(now())

            advanceTimeBy(500.milliseconds)
            val fast = backoff.next(young)
            assertIs<ReconnectWait.NetworkChanged>(fast)
            assertEquals(200.milliseconds, fast.delay)
            assertEquals("RECONNECTING in 200ms (network changed 500ms ago; last attempt lived 10ms)", fast.line)

            advanceTimeBy(4_499.milliseconds)
            assertEquals(200.milliseconds, backoff.next(young).delay, "4.999 s after the change")
            advanceTimeBy(1.milliseconds)
            assertEquals(listOf(3, 6, 12).map { it.seconds }, backoff.delays(young, 3), "the window is over: the ladder starts again")
        }

    /** A change long before the attempt ended still means the network is not the one the ladder climbed on. */
    @Test
    fun aChangeOlderThanTheFastWindowStillRestartsTheLadder() =
        runTest {
            val backoff = backoff()
            backoff.delays(young, 4)
            device.networkChanged(now())
            advanceTimeBy(100.seconds)
            assertEquals(3.seconds, backoff.next(young).delay)
        }

    @Test
    fun aWaitWithNoNetworkChangeRunsItsWholeDelay() =
        runTest {
            val backoff = backoff()
            val wait = backoff.next(young)
            assertEquals(WaitEnd.Elapsed, backoff.wait(wait))
            assertEquals(3.seconds, now())
        }

    @Test
    fun aNetworkChangeDuringTheWaitEndsItAtOnce() =
        runTest {
            val backoff = backoff()
            backoff.delays(young, 2)
            val wait = backoff.next(young)
            assertEquals(12.seconds, wait.delay)
            val end = async { backoff.wait(wait) }

            advanceTimeBy(4.seconds)
            runCurrent()
            assertFalse(end.isCompleted, "nothing changed yet")
            device.networkChanged(now())
            runCurrent()

            val woke = assertIs<WaitEnd.NetworkChanged>(end.await())
            assertEquals(WaitEnd.NetworkChanged(after = 4.seconds, planned = 12.seconds), woke)
            assertEquals(4.seconds, now())
            assertEquals("RECONNECT-EARLY network changed 4000ms into the 12s wait", woke.line)
            assertEquals(200.milliseconds, backoff.next(young).delay, "and the attempt after it is in the fast window")
        }

    /**
     * The change lands after the wait was planned and before the waiter suspends: the plan carries the
     * reading it was made from, so the wait sees a newer one the moment it starts and does not sleep
     * through it.
     */
    @Test
    fun aChangeBetweenThePlanAndTheWaitEndsTheWaitWithoutSleeping() =
        runTest {
            val backoff = backoff()
            val wait = backoff.next(young)
            device.networkChanged(now())

            assertEquals(WaitEnd.NetworkChanged(after = Duration.ZERO, planned = 3.seconds), backoff.wait(wait))
            assertEquals(Duration.ZERO, now())
        }

    /** The change that planned a fast wait is already acted on: it does not also cut that wait short. */
    @Test
    fun theChangeAWaitWasPlannedFromDoesNotWakeIt() =
        runTest {
            val backoff = backoff()
            device.networkChanged(now())
            val wait = backoff.next(young)

            assertEquals(WaitEnd.Elapsed, backoff.wait(wait))
            assertEquals(200.milliseconds, now())
        }

    /** A change between one attempt's end and the next plan — no wait in progress to wake — still counts. */
    @Test
    fun aChangeWhileTheAttemptRanCountsAtThePlan() =
        runTest {
            val backoff = backoff()
            backoff.delays(young, 3)
            advanceTimeBy(30.seconds)
            device.networkChanged(now())
            advanceTimeBy(1.seconds)
            assertEquals(200.milliseconds, backoff.next(young).delay)
        }
}
