package com.ditchoom.transport.loop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Pass detection on a virtual clock, which may read the same time for two passes. */
class LatenessPassTests {
    @Test
    fun aSecondPassBegunAtTheSameReadingIsRunning() {
        val cell = LatenessCell()
        cell.passBegan(100)
        cell.passEnded()
        cell.passBegan(100)
        assertTrue(cell.read(Nanos(100)).passRunningFor == Duration.ZERO)
        assertEquals(50.nanoseconds, cell.read(Nanos(150)).passRunningFor, "the second pass is still running once the clock moves on")
    }

    @Test
    fun anEndedPassIsNotRunning() {
        val cell = LatenessCell()
        cell.passBegan(100)
        cell.passEnded()
        assertEquals(Duration.ZERO, cell.read(Nanos(500)).passRunningFor)
    }

    @Test
    fun aPassBegunTwiceWithoutAnEndStaysOnePassAndMovesItsStart() {
        val cell = LatenessCell()
        cell.passBegan(100)
        cell.passBegan(300)
        assertEquals(100.nanoseconds, cell.read(Nanos(400)).passRunningFor)
        cell.passEnded()
        assertEquals(Duration.ZERO, cell.read(Nanos(400)).passRunningFor)
    }
}
