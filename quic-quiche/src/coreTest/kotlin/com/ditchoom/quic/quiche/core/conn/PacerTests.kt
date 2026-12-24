package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PacerTests {
    private val ms = 1_000_000L
    private val pacer = Pacer(PacingRule.ByQuiche(allowanceNanos = ms, mismatch = MismatchResponse.Fail), ClockVerdict.Unjudged)

    @Test
    fun aDatagramDueWithinTheAllowanceDoesNotHold() {
        assertEquals(Due.Now, pacer.sent(DepartsAt(ms), now = Nanos(0)))
        assertEquals(PaceState.Free, pacer.state(Nanos(0)))
    }

    @Test
    fun aDatagramDueLaterHoldsUntilItsTimeAndOffersIt() {
        assertEquals(Due.Hold, pacer.sent(DepartsAt(5 * ms), now = Nanos(0)))
        assertEquals(5 * ms, pacer.aheadNanos())
        assertEquals(PaceState.Holding, pacer.state(Nanos(3 * ms)))
        val sink = WakeSink()
        pacer.offerWake(sink, Nanos(0))
        assertEquals(WakeState.Asked, sink.state())
        assertEquals(Nanos(5 * ms), sink.earliest())
        assertEquals(PaceState.Free, pacer.state(Nanos(4 * ms + 1)))
    }

    /** A hold whose time came offers nothing: a serve that does not write cannot free it, and would be woken again at once. */
    @Test
    fun aHoldThatIsDueOffersNoWake() {
        pacer.sent(DepartsAt(5 * ms), now = Nanos(0))
        val ahead = WakeSink()
        pacer.offerWake(ahead, Nanos(5 * ms - 1))
        assertEquals(WakeState.Asked, ahead.state())
        val due = WakeSink()
        pacer.offerWake(due, Nanos(5 * ms))
        assertEquals(WakeState.NotAsked, due.state())
        val past = WakeSink()
        pacer.offerWake(past, Nanos(6 * ms))
        assertEquals(WakeState.NotAsked, past.state())
    }

    /** A collapsed link's BBR2 paces seconds ahead: still pacing, so still held. */
    @Test
    fun aDatagramDueAnHourAheadIsHeldForAnHour() {
        val hour = 3_600_000 * ms
        assertEquals(Due.Hold, pacer.sent(DepartsAt(hour), now = Nanos(0)))
        assertEquals(PaceState.Holding, pacer.state(Nanos(hour - 2 * ms)))
        val sink = WakeSink()
        pacer.offerWake(sink, Nanos(0))
        assertEquals(Nanos(hour), sink.earliest())
    }

    @Test
    fun aFirstStampBetweenTheReadingsAroundItsWriteAgrees() {
        assertEquals(ClockVerdict.Agrees, pacer.judge(DepartsAt(5 * ms), before = Nanos(5 * ms), after = Nanos(9 * ms)))
        assertEquals(ClockVerdict.Agrees, pacer.verdict())
    }

    @Test
    fun aFirstStampWithinTheToleranceOutsideTheReadingsAgrees() {
        val tolerance = Pacer.CLOCK_TOLERANCE_NANOS
        assertEquals(ClockVerdict.Agrees, pacer.judge(DepartsAt(5 * ms - tolerance), before = Nanos(5 * ms), after = Nanos(5 * ms)))
        assertEquals(ClockVerdict.Agrees, pacer.judge(DepartsAt(5 * ms + tolerance), before = Nanos(5 * ms), after = Nanos(5 * ms)))
    }

    @Test
    fun aFirstStampBehindTheWritesStartDiffersByHowFarBehind() {
        val verdict = assertIs<ClockVerdict.Differs>(pacer.judge(DepartsAt(2 * ms), before = Nanos(10 * ms), after = Nanos(11 * ms)))
        assertEquals(-8 * ms, verdict.offsetNanos)
    }

    @Test
    fun aFirstStampAheadOfTheWritesEndDiffersByHowFarAhead() {
        val verdict = assertIs<ClockVerdict.Differs>(pacer.judge(DepartsAt(20 * ms), before = Nanos(10 * ms), after = Nanos(11 * ms)))
        assertEquals(9 * ms, verdict.offsetNanos)
    }
}
