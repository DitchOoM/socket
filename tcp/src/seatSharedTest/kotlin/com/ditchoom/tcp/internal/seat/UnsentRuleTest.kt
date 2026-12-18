package com.ditchoom.tcp.internal.seat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The unsent limit's rule on a virtual clock: nothing here reads a time or a socket. */
class UnsentRuleTest {
    private val ms = 1_000_000L
    private val kib = 1024L

    /** A virtual connection: one wait after another, each [cycle] a wait, a wake, and writes until the next wait. */
    private class Connection(
        val rule: UnsentRule = UnsentRule(),
        var clock: Long = 1_000_000_000L,
    ) {
        var roundTrip = 0L

        init {
            rule.parked(clock)
        }

        /**
         * One cycle of [lengthNanos]: the kernel drains half the limit in [drainNanos] and wakes the owner, who is absent for
         * [absentNanos] of the cycle and then writes [bytes] before it waits again.
         */
        fun cycle(
            bytes: Long,
            lengthNanos: Long,
            absentNanos: Long,
            drainNanos: Long = 0L,
        ) {
            val wakeAt = clock + drainNanos
            val ends = clock + lengthNanos
            rule.woken(wakeAt, ends - absentNanos, RoundTrip { roundTrip })
            rule.wrote(bytes)
            clock = ends
            rule.parked(clock)
        }
    }

    @Test
    fun theLimitStartsAtTheFloor() {
        assertEquals(64 * kib, UnsentRule().limit)
    }

    @Test
    fun aFirstWaitHasNoCycleBehindItAndChangesNothing() {
        val rule = UnsentRule()
        assertFalse(rule.parked(5_000_000_000L))
        assertEquals(64 * kib, rule.limit)
    }

    @Test
    fun theLimitRisesAtOnceToTwiceTheRateTimesTheAbsence() {
        val c = Connection()
        // 1 MiB taken in a 4 ms cycle of which the owner was absent for 3 ms: 2 x 1 MiB x (3/4) = 1.5 MiB, in one step.
        c.cycle(bytes = 1024 * kib, lengthNanos = 4 * ms, absentNanos = 3 * ms)
        assertEquals(1536 * kib, c.rule.limit)
    }

    @Test
    fun theLimitFallsByAnEighthACycleAndStopsAtTheFloor() {
        val c = Connection()
        c.cycle(bytes = 1024 * kib, lengthNanos = 4 * ms, absentNanos = 4 * ms)
        assertEquals(2048 * kib, c.rule.limit)
        // The owner is now always there: the need is nothing, so each cycle gives back an eighth.
        var expected = c.rule.limit
        repeat(5) {
            c.cycle(bytes = 8 * kib, lengthNanos = 1 * ms, absentNanos = 0L)
            expected -= expected / 8
            assertEquals(expected, c.rule.limit)
        }
        repeat(60) { c.cycle(bytes = 8 * kib, lengthNanos = 1 * ms, absentNanos = 0L) }
        assertEquals(64 * kib, c.rule.limit)
    }

    @Test
    fun theLimitNeverPassesTheCeilingNorFallsBelowTheFloor() {
        val c = Connection()
        c.cycle(bytes = 64L * 1024 * kib, lengthNanos = 1 * ms, absentNanos = 1 * ms)
        assertEquals(4L * 1024 * kib, c.rule.limit)
        val d = Connection()
        d.cycle(bytes = 0, lengthNanos = 1 * ms, absentNanos = 0)
        assertEquals(64 * kib, d.rule.limit)
    }

    @Test
    fun aConnectionThatNeverWaitsNeverMoves() {
        val rule = UnsentRule()
        repeat(1000) { rule.wrote(64 * kib) }
        assertEquals(64 * kib, rule.limit)
    }

    @Test
    fun aStalledConnectionAfterAFastPhaseDropsFast_notAnEighthACycle() {
        val c = Connection()
        c.roundTrip = 20 * ms
        c.cycle(bytes = 4L * 1024 * kib, lengthNanos = 4 * ms, absentNanos = 4 * ms)
        assertEquals(4L * 1024 * kib, c.rule.limit)
        // The reader stops: each wake now comes a second after the wait began, far more than one round trip, and the kernel
        // takes only what a half-drained limit frees.
        var cycles = 0
        while (c.rule.limit > 64 * kib) {
            c.cycle(bytes = c.rule.limit / 2, lengthNanos = 1_000 * ms, absentNanos = 0L, drainNanos = 1_000 * ms)
            cycles++
            assertTrue(cycles <= 7, "a stalled connection must be at the floor within 7 cycles, was ${c.rule.limit} after $cycles")
        }
        assertEquals(64 * kib, c.rule.limit)
    }

    @Test
    fun theSameStallWithoutTheHalvingFallsOnlyAnEighthACycle() {
        // The control of the test above: with a round trip the wait does not exceed, the limit gives back an eighth a cycle.
        val c = Connection()
        c.roundTrip = 5_000 * ms
        c.cycle(bytes = 4L * 1024 * kib, lengthNanos = 4 * ms, absentNanos = 4 * ms)
        repeat(7) { c.cycle(bytes = c.rule.limit / 2, lengthNanos = 1_000 * ms, absentNanos = 0L, drainNanos = 1_000 * ms) }
        assertTrue(c.rule.limit > 1024 * kib, "an eighth a cycle is still above 1 MiB after 7 cycles: ${c.rule.limit}")
    }

    @Test
    fun aWaitShorterThanOneRoundTripNeverHalves() {
        val c = Connection()
        c.roundTrip = 100 * ms
        c.cycle(bytes = 1024 * kib, lengthNanos = 4 * ms, absentNanos = 4 * ms)
        val high = c.rule.limit
        // A 5 ms wake on a 100 ms path: the kernel drained half the limit well inside a round trip.
        c.cycle(bytes = high / 2, lengthNanos = 6 * ms, absentNanos = 1 * ms, drainNanos = 5 * ms)
        assertTrue(c.rule.limit >= high - high / 8, "no halving: ${c.rule.limit} of $high")
    }

    @Test
    fun theRoundTripIsAskedOnlyOfALongWait() {
        val c = Connection()
        var asked = 0
        c.rule.woken(c.clock + 500_000L, c.clock, RoundTrip { asked++.toLong() })
        assertEquals(0, asked)
    }

    @Test
    fun aLateLoopRaisesTheLimitAboveWhatAFastKernelWouldNeed() {
        // The late-loop case: the kernel drains 128 KiB in 50 us, but the loop is 2 ms late each time. rate x absence is
        // what bridges the lateness: 2 x 128 KiB x (2 ms / 2.05 ms) is about 250 KiB, well above the 64 KiB floor.
        val c = Connection()
        c.cycle(bytes = 128 * kib, lengthNanos = 2_050_000L, absentNanos = 2_000_000L)
        assertTrue(c.rule.limit > 200 * kib, "limit ${c.rule.limit}")
    }

    @Test
    fun peakUnsentOnlyRises() {
        val rule = UnsentRule()
        rule.sawUnsent(10)
        rule.sawUnsent(5)
        assertEquals(10, rule.peakUnsent)
    }
}
