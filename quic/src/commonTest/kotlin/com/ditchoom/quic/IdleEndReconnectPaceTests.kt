package com.ditchoom.quic

import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A connection that ended in the idle time of a required move was ended as NoUsablePath until now. A session's plan must not dial faster in a
 * dead network because of the new name: every dial here fails at once, in virtual time, and the dials in ten minutes are counted.
 */
@OptIn(ExperimentalSansIoApi::class)
class IdleEndReconnectPaceTests {
    private fun dialsIn(
        end: Failure,
        window: kotlin.time.Duration,
    ): Int {
        var dials = 0
        var now = 0L
        while (true) {
            val next = Reconnect.Exponential.decide(end, dials + 1, Nanos(now)).fold({ return dials }, { it.raw })
            if (next > window.inWholeNanoseconds) return dials
            dials++
            now = next
        }
    }

    @Test
    fun anIdleEndIsDialedNoFasterThanTheNoUsablePathItWasNamed() {
        val idle = QuicConnectionEnd.TimedOut.Idle(LocalStall.Observed.None).asEnd()
        val before =
            QuicConnectionEnd.Network.Gone.NoPathLeft
                .asEnd()
        assertTrue(idle is End.Lost && before is End.Lost)
        assertTrue(dialsIn(idle, 10.minutes) > 1, "the plan dials an idle end again")
        assertEquals(dialsIn(before, 10.minutes), dialsIn(idle, 10.minutes), "dials in ten minutes of a dead network")
    }

    @Test
    fun everyEndThatReadsIdleIsDialedAtTheSamePace() {
        val pace = dialsIn(QuicConnectionEnd.TimedOut.Idle(LocalStall.Observed.None).asEnd(), 10.minutes)
        assertEquals(
            pace,
            dialsIn(
                QuicConnectionEnd.Network.Gone.NoNetwork
                    .asEnd(),
                10.minutes,
            ),
        )
        assertEquals(
            pace,
            dialsIn(
                QuicConnectionEnd.Network.Gone
                    .AddressGone(QuicEndedAfter.IdleTime)
                    .asEnd(),
                10.minutes,
            ),
        )
    }
}
