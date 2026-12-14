@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The marks every age and bound in the library is measured with move only with the clock they were made from. */
class ClockMarksTests {
    @Test
    fun aMarkMeasuresWhatItsClockMoved() {
        val clock = VirtualClock()
        val marks = clock.asTimeSource()
        val first = marks.markNow()
        clock.advance(3.seconds.inWholeNanoseconds)
        val second = marks.markNow()
        clock.advance(2.seconds.inWholeNanoseconds)
        assertEquals(5.seconds, first.elapsedNow())
        assertEquals(2.seconds, second.elapsedNow())
        assertEquals(3.seconds, second - first)
        assertTrue(first < second)
        assertTrue((first + 10.seconds).elapsedNow() < (second - 0.seconds).elapsedNow() + 5.seconds)
    }

    @Test
    fun theProcessClocksReadForward() {
        val marks = Clocks.System.marks
        val began = marks.markNow()
        assertTrue(began.elapsedNow() >= 0.seconds)
    }
}
