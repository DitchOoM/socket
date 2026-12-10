package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.sched.HostKernel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class LoopChoiceTests {
    private val busy = LoopChoice.BUSY_PERMILLE
    private val idle = 0

    @Test
    fun noLoopStartedTakesTheFirstSlot() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        (0 until 4).forEach(c::unstarted)
        assertEquals(0, c.chosen())
    }

    @Test
    fun anIdleLoopWithConnectionsTakesTheNextOneOverAnUnstartedSlot() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        c.running(0, 63L, idle)
        (1 until 4).forEach(c::unstarted)
        assertEquals(0, c.chosen())
    }

    @Test
    fun ofTheLoopsNotBusyTheDensestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        c.running(0, 3L, idle)
        c.running(1, 40L, busy - 1)
        c.running(2, 41L, busy)
        c.running(3, 9L, idle)
        assertEquals(1, c.chosen())
    }

    @Test
    fun aBusyLoopSpillsToAnUnstartedSlot() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        c.running(0, 30L, busy)
        c.unstarted(1)
        c.unstarted(2)
        assertEquals(1, c.chosen())
    }

    @Test
    fun withEveryLoopStartedAndBusyTheFewestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        c.running(0, 30L, busy)
        c.running(1, 12L, 900)
        c.running(2, 20L, 1_000)
        assertEquals(1, c.chosen())
    }

    @Test
    fun aLoopNotBusyIsPreferredToStartingAnother() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 64L))
        c.running(0, 30L, busy)
        c.running(1, 1L, busy - 1)
        c.unstarted(2)
        assertEquals(1, c.chosen())
    }

    @Test
    fun spreadTakesTheFewestCountingAnUnstartedSlotAsNone() {
        val c = LoopChoice(LoopPlacing.Spread)
        c.running(0, 1L, idle)
        c.unstarted(1)
        assertEquals(1, c.chosen())
        val all = LoopChoice(LoopPlacing.Spread)
        all.running(0, 2L, idle)
        all.running(1, 1L, idle)
        assertEquals(1, all.chosen())
    }

    @Test
    fun spreadKeepsAnEmptiedLoopOverStartingAnother() {
        // A failed connect gave its seat back: the started loop holds none, as many as the slot not started.
        val c = LoopChoice(LoopPlacing.Spread)
        c.running(0, 0L, idle)
        c.unstarted(1)
        assertEquals(0, c.chosen())
    }

    @Test
    fun aFullLoopOpensTheNextEvenWhenIdle() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 16L))
        c.running(0, 16L, idle)
        c.unstarted(1)
        assertEquals(1, c.chosen())
        val below = LoopChoice(LoopPlacing.Dense(cap = 16L))
        below.running(0, 15L, idle)
        below.unstarted(1)
        assertEquals(0, below.chosen())
    }

    @Test
    fun ofLoopsBelowTheCapTheDensestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 16L))
        c.running(0, 16L, idle)
        c.running(1, 9L, idle)
        c.running(2, 3L, idle)
        assertEquals(1, c.chosen())
    }

    @Test
    fun withEveryLoopFullTheFewestTakesIt() {
        val c = LoopChoice(LoopPlacing.Dense(cap = 16L))
        c.running(0, 18L, idle)
        c.running(1, 16L, idle)
        assertEquals(1, c.chosen())
    }

    @Test
    fun darwinPlacesDenseUnderTheCapAndEveryOtherKernelSpreads() {
        assertEquals(LoopPlacing.DENSE_CAP, assertIs<LoopPlacing.Dense>(placingOf(HostKernel.Darwin)).cap)
        for (kernel in listOf(HostKernel.Linux, HostKernel.Windows, HostKernel.Other)) {
            assertIs<LoopPlacing.Spread>(placingOf(kernel), "$kernel")
        }
    }
}
