package com.ditchoom.io.loop.uring

import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** What the ring's loop asks of its operations' deadlines, on clocks the test holds. */
class RingDeadlinesTests {
    private var issued = 0L

    private fun operation(
        timeout: Duration,
        marks: TimeSource.WithComparableMarks,
    ) = SubmissionRequest(++issued, CompletableDeferred(), expiryAfter(timeout, marks), SubmissionKind.Awaited) { _, _ -> }

    @Test
    fun aWaitIsExactToTheNanosecondAndNeverCutToNone() {
        fun wait(of: Duration) = KernelWait.of(of.inWholeNanoseconds).let { it.seconds to it.nanosOfSecond }
        assertEquals(0L to 500_000L, wait(500.microseconds))
        assertEquals(0L to 1L, wait(1.nanoseconds))
        assertEquals(0L to 999_999L, wait(999_999.nanoseconds))
        assertEquals(1L to 500_000_001L, wait(1.5.seconds + 1.nanoseconds))
        assertEquals(0L to 0L, wait(Duration.ZERO))
        assertEquals(0L to 0L, wait((-3).milliseconds))
    }

    @Test
    fun theLoopWaitsToTheEarliestDeadlineAndNoLongerThanItMay() {
        val clock = TestTimeSource()
        val deadlines = RingDeadlines()
        assertEquals(1.seconds.inWholeNanoseconds, deadlines.waitWithin(1.seconds).nanos)
        deadlines.arm(operation(Duration.INFINITE, clock))
        deadlines.arm(operation(5.seconds, clock))
        assertEquals(1.seconds.inWholeNanoseconds, deadlines.waitWithin(1.seconds).nanos)
        deadlines.arm(operation(300.microseconds, clock))
        assertEquals(300_000L, deadlines.waitWithin(1.seconds).nanos)
        clock += 299_999.nanoseconds
        assertEquals(1L, deadlines.waitWithin(1.seconds).nanos)
        clock += 1.hours
        assertEquals(0L, deadlines.waitWithin(1.seconds).nanos)
    }

    @Test
    fun anOperationIsOverdueWhenItsDeadlineHasPassedAndNotBefore() {
        val clock = TestTimeSource()
        val deadlines = RingDeadlines()
        val late = operation(2.seconds, clock).also(deadlines::arm)
        val early = operation(1.seconds, clock).also(deadlines::arm)
        deadlines.arm(operation(365_000.days, clock))
        clock += 1.seconds - 1.nanoseconds
        deadlines.expire()
        assertFalse(deadlines.hasOverdue)
        clock += 1.nanoseconds + 1.seconds
        deadlines.expire()
        assertSame(early, deadlines.nextOverdue())
        assertSame(late, deadlines.nextOverdue())
        assertFalse(deadlines.hasOverdue)
    }

    @Test
    fun anOperationThatEndedIsNeverOverdue() {
        val clock = TestTimeSource()
        val deadlines = RingDeadlines()
        val ended = operation(1.seconds, clock).also(deadlines::arm)
        deadlines.ended(ended)
        clock += 2.seconds
        deadlines.expire()
        assertFalse(deadlines.hasOverdue)
        assertEquals(1.seconds.inWholeNanoseconds, deadlines.waitWithin(1.seconds).nanos)
    }

    @Test
    fun eachDeadlineIsMeasuredOnItsCallersClock() {
        val still = TestTimeSource()
        val moving = TestTimeSource()
        val deadlines = RingDeadlines()
        deadlines.arm(operation(1.seconds, still))
        moving += 3.hours
        val due = operation(10.seconds, moving).also(deadlines::arm)
        moving += 10.seconds
        deadlines.expire()
        assertSame(due, deadlines.nextOverdue())
        assertFalse(deadlines.hasOverdue, "a deadline fell due although its clock stood still")
        still += 1.seconds
        deadlines.expire()
        assertTrue(deadlines.hasOverdue)
    }

    /** A clock that stands at 0 and jumps by [by] right after its read number [read]. */
    private class JumpingClock(
        private val read: Int,
        private val by: Duration,
    ) : AbstractLongTimeSource(DurationUnit.NANOSECONDS) {
        var reads = 0
            private set

        override fun read(): Long = if (++reads > read) by.inWholeNanoseconds else 0L
    }

    /** The moment is fixed when the operation is made: a clock that passes it between any two reads of the loop's makes it overdue. */
    @Test
    fun aClockThatPassesTheMomentBetweenTwoReadsMakesTheOperationOverdue() {
        // Read 1 is the clock's own zero and read 2 the mark the moment is counted from.
        for (read in 2..6) {
            val clock = JumpingClock(read, 1.seconds)
            val deadlines = RingDeadlines()
            deadlines.arm(operation(1.seconds, clock))
            while (clock.reads <= read) deadlines.expire()
            deadlines.expire()
            assertTrue(deadlines.hasOverdue, "the clock passed the moment after read $read")
        }
    }
}
