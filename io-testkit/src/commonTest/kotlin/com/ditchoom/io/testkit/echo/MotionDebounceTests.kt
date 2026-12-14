package com.ditchoom.io.testkit.echo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MotionDebounceTests {
    private fun MotionDebounce.at(
        time: Duration,
        moving: Boolean? = null,
    ): MotionDebounce.Step {
        if (moving != null) report(moving, time)
        return settle(time)
    }

    @Test
    fun aBlipShorterThanTheEntryHoldNeverMovesTheDevice() {
        val debounce = MotionDebounce()
        assertEquals(MotionDebounce.Step.Same, debounce.at(10.seconds, moving = true))
        assertEquals(MotionDebounce.Step.Same, debounce.at(12.seconds, moving = false))
        assertEquals(MotionDebounce.Step.Same, debounce.at(30.seconds))
        assertFalse(debounce.moving)
    }

    @Test
    fun movingHeldForTheEntryHoldMovesTheDeviceAndCountsTheReportsItFolded() {
        val debounce = MotionDebounce()
        debounce.at(10.seconds, moving = true)
        debounce.at(11.seconds, moving = true)
        assertEquals(MotionDebounce.Step.Same, debounce.at(14.seconds + 900.milliseconds))
        assertEquals(MotionDebounce.Step.Changed(moving = true, rawReports = 2), debounce.at(15.seconds))
        assertTrue(debounce.moving)
        assertEquals(MotionDebounce.Step.Same, debounce.at(16.seconds))
    }

    @Test
    fun aShortStillInsideATripDoesNotEndIt() {
        val debounce = MotionDebounce()
        debounce.at(0.seconds, moving = true)
        debounce.at(5.seconds)
        assertTrue(debounce.moving)
        // 3.5 s still is the 90th percentile of this morning's gaps: the trip goes on.
        debounce.at(20.seconds, moving = false)
        assertEquals(MotionDebounce.Step.Same, debounce.at(23.seconds + 500.milliseconds))
        debounce.at(23.seconds + 600.milliseconds, moving = true)
        assertEquals(MotionDebounce.Step.Same, debounce.at(40.seconds))
        assertTrue(debounce.moving)
    }

    @Test
    fun stillHeldForTheExitHoldEndsTheTrip() {
        val debounce = MotionDebounce()
        debounce.at(0.seconds, moving = true)
        debounce.at(5.seconds)
        debounce.at(20.seconds, moving = false)
        assertEquals(MotionDebounce.Step.Changed(moving = false, rawReports = 1), debounce.at(25.seconds))
        assertFalse(debounce.moving)
    }

    @Test
    fun repeatingTheSameAnswerDoesNotRestartTheClock() {
        val debounce = MotionDebounce()
        debounce.at(0.seconds, moving = true)
        debounce.at(3.seconds, moving = true)
        assertEquals(MotionDebounce.Step.Changed(moving = true, rawReports = 2), debounce.at(5.seconds))
    }
}
