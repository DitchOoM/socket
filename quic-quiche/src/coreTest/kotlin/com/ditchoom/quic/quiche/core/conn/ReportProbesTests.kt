package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.path.ASK_AGAIN_NANOS
import com.ditchoom.quic.quiche.core.path.NetworkWatch
import com.ditchoom.quic.quiche.core.path.Probes
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.time.WakeState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How often reports of the system's have the path probed, by hand. */
class ReportProbesTests {
    private val probes = NetworkWatch(Nanos(0L), IdleTimeout.Never)

    @Test
    fun theFirstReportProbesAtOnceAndTheNextIsOwedAFirstWaitLater() {
        assertEquals(Probes.Leave, probes.reported(Nanos(SAID)))
        assertEquals(WakeState.NotAsked, wake().state(), "nothing is owed")
        assertEquals(Probes.Wait, probes.reported(Nanos(SAID + 1)))
        assertEquals(Nanos(SAID + ASK_AGAIN_NANOS), wake().earliest(), "the second report was dropped")
        assertEquals(Probes.Wait, probes.probesDue(Nanos(SAID + ASK_AGAIN_NANOS - 1)))
        assertEquals(Probes.Leave, probes.probesDue(Nanos(SAID + ASK_AGAIN_NANOS)))
        assertEquals(WakeState.NotAsked, wake().state(), "what was owed is owed still")
    }

    @Test
    fun aReportAFirstWaitAfterTheLastProbesAtOnce() {
        probes.reported(Nanos(SAID))
        assertEquals(Probes.Leave, probes.reported(Nanos(SAID + ASK_AGAIN_NANOS)))
    }

    /** However many reports come and whenever, the probes they ask for are a first wait apart, and the last report has its own after it. */
    @Test
    fun reportsNeverProbeTwiceInAFirstWait() {
        val first = ASK_AGAIN_NANOS
        for (every in listOf(first / 100, first / 3, first - 1, first + 1, 5 * first / 2)) {
            val probes = NetworkWatch(Nanos(0L), IdleTimeout.Never)
            val left = ArrayList<Long>()
            val step = ASK_AGAIN_NANOS / 200
            var said = 0L
            var now = 0L
            while (now < 61 * ASK_AGAIN_NANOS) {
                if (probes.probesDue(Nanos(now)) == Probes.Leave) left += now
                if (now < 60 * ASK_AGAIN_NANOS && now >= said + every) {
                    said = now
                    if (probes.reported(Nanos(now)) == Probes.Leave) left += now
                }
                now += step
            }
            assertTrue(left.zipWithNext { a, b -> b - a }.all { it >= ASK_AGAIN_NANOS }, "a report every $every: $left")
            assertTrue(left.last() >= said, "the last report, one every $every, had no probe: $said, $left")
        }
    }

    private fun wake() = WakeSink().also { probes.offerWake(it) }

    private companion object {
        const val SAID = 5_000_000_000L
    }
}
