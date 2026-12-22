@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.testkit

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The clock under the meter is the test's virtual one, so every share is exact and nothing waits in real time. */
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
class DeadlineMeterTests {
    private fun kotlinx.coroutines.test.TestScope.armedAndCancelledAt(
        meter: DeadlineMeter,
        limit: kotlin.time.Duration,
        after: kotlin.time.Duration,
    ) {
        val clock = meter.meter(testScheduler.virtualClocks().monotonic)
        val waiting = backgroundScope.async { clock.sleepUntil(clock.now().after(limit)) }
        runCurrent()
        advanceTimeBy(after)
        runCurrent()
        waiting.cancel()
        runCurrent()
    }

    @Test
    fun aTestThatUsedSixtyPercentOfATenSecondLimitFailsNamingIt() =
        runTest {
            val meter = DeadlineMeter()
            armedAndCancelledAt(meter, limit = 10.seconds, after = 6.seconds)
            val failure = assertFailsWith<AssertionError> { meter.assertWithin("HandshakeTests.connects") }
            val text = failure.message.orEmpty()
            assertTrue("HandshakeTests.connects" in text, text)
            assertTrue("10s" in text && "60.0%" in text, text)
        }

    @Test
    fun aTestThatUsedAFifthOfTheLimitPasses() =
        runTest {
            val meter = DeadlineMeter()
            armedAndCancelledAt(meter, limit = 10.seconds, after = 2.seconds)
            meter.assertWithin("HandshakeTests.connects")
            assertEquals(0.2, meter.cancelled().single().share, 0.001)
        }

    @Test
    fun aDeadlineThatRanOutIsReportedApartAndFailsOnlyWhenAsked() =
        runTest {
            val meter = DeadlineMeter()
            val clock = meter.meter(testScheduler.virtualClocks().monotonic)
            backgroundScope.async { clock.sleepUntil(clock.now().after(3.seconds)) }
            runCurrent()
            advanceTimeBy(3.seconds + 1.milliseconds)
            runCurrent()
            assertEquals(1, meter.ranOut().size)
            assertEquals(emptyList(), meter.cancelled())
            meter.assertWithin("WaitsForTheLimit")
            assertFailsWith<AssertionError> { meter.assertNoneRanOut("WaitsForTheLimit") }
        }

    @Test
    fun aDeadlineShorterThanTheShortestIsNotRead() =
        runTest {
            val meter = DeadlineMeter()
            armedAndCancelledAt(meter, limit = 200.milliseconds, after = 190.milliseconds)
            assertEquals(emptyList(), meter.cancelled() + meter.ranOut())
        }

    @Test
    fun aShareIsTextedFromWholeTenthsOnEveryPlatform() {
        assertEquals("60.0%", percent(0.6))
        assertEquals("12.5%", percent(0.125))
        assertEquals("50.0%", percent(0.5))
    }
}
