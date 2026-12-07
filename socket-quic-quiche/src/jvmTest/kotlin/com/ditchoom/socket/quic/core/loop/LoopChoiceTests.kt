package com.ditchoom.socket.quic.core.loop

import kotlin.test.Test
import kotlin.test.assertEquals

class LoopChoiceTests {
    private val busy = LoopChoice.BUSY_PERMILLE
    private val idle = 0

    @Test
    fun noLoopStartedTakesTheFirstSlot() {
        val c = LoopChoice(LoopPlacing.Dense())
        (0 until 4).forEach(c::unstarted)
        assertEquals(0, c.chosen())
    }

    @Test
    fun anIdleLoopWithConnectionsTakesTheNextOneOverAnUnstartedSlot() {
        val c = LoopChoice(LoopPlacing.Dense())
        c.running(0, 63L, idle)
        (1 until 4).forEach(c::unstarted)
        assertEquals(0, c.chosen())
    }

    @Test
    fun ofTheLoopsNotBusyTheDensestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense())
        c.running(0, 3L, idle)
        c.running(1, 40L, busy - 1)
        c.running(2, 41L, busy)
        c.running(3, 9L, idle)
        assertEquals(1, c.chosen())
    }

    @Test
    fun aBusyLoopSpillsToAnUnstartedSlot() {
        val c = LoopChoice(LoopPlacing.Dense())
        c.running(0, 30L, busy)
        c.unstarted(1)
        c.unstarted(2)
        assertEquals(1, c.chosen())
    }

    @Test
    fun withEveryLoopStartedAndBusyTheFewestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense())
        c.running(0, 30L, busy)
        c.running(1, 12L, 900)
        c.running(2, 20L, 1_000)
        assertEquals(1, c.chosen())
    }

    @Test
    fun aLoopNotBusyIsPreferredToStartingAnother() {
        val c = LoopChoice(LoopPlacing.Dense())
        c.running(0, 30L, busy)
        c.running(1, 1L, busy - 1)
        c.unstarted(2)
        assertEquals(1, c.chosen())
    }

    @Test
    fun spreadStartsEveryLoopBeforeAnyTakesASecond() {
        val c = LoopChoice(LoopPlacing.Spread)
        c.running(0, 1L, idle)
        c.unstarted(1)
        assertEquals(1, c.chosen())
        val all = LoopChoice(LoopPlacing.Spread)
        all.running(0, 2L, idle)
        all.running(1, 1L, idle)
        assertEquals(1, all.chosen())
    }
}
