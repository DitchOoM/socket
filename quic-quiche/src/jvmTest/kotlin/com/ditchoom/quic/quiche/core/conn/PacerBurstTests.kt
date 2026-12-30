package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a paced sender that woke late puts on the wire at once, and what that does to others on its line (quiche patch 0083). RFC 9002,
 * section 7.7: a burst SHOULD stay within the initial window, ten datagrams of 1200 bytes; where 2 ms of the rate are more, those are the
 * bound, 64 KB at most, as a send quantum. The core's loop sends what is due within its
 * timer's step of 1 ms in one turn, late or not, so at rates that carry more than an initial window in 1 ms that step is the bound.
 */
class PacerBurstTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aSenderThatWokeLateSendsNoMoreAtOnceThanTheInitialWindowOrTwoMillisecondsOfItsRate() =
        recordedTest {
            skipOnMissingNativeLib(PacerBurstTests::class) {
                for (rate in listOf(1_000_000L, 5_000_000L, 20_000_000L, 50_000_000L)) {
                    val step = rate / 1_000 * PROBE_PERCENT / 100
                    val most = maxOf(INITIAL_WINDOW, minOf(step * 2, MOST_BURST), step + DATAGRAM)
                    for (held in listOf(5, 10, 15)) {
                        val burst = burstAfter(held.milliseconds, rate)
                        assertTrue(burst <= most, "$rate B/s, held for $held ms: $burst bytes at once, at most $most")
                    }
                }
            }
        }

    /** A host all of whose wakes are 1 ms late, those for arrivals too, still fills a line that opened; it stayed at 7 % of 5 MB/s. */
    @Test
    fun aHostWhoseEveryWakeIsLateFillsTheLine() =
        recordedTest {
            skipOnMissingNativeLib(PacerBurstTests::class) {
                for (rate in listOf(FAST, FAST * 4, FAST * 10)) {
                    val rig = PacedFlows(ONE_WAY, rate * 8 / 100)
                    try {
                        val flow = rig.open(env, options(), late = 1.milliseconds, arrivalsLate = 1.milliseconds)
                        rig.run(500.milliseconds)
                        rig.bytesPerSecond = rate
                        rig.run(2_000.milliseconds)
                        val before = flow.got
                        rig.run(3_000.milliseconds)
                        val percent = (flow.got - before) * 100 / rate
                        assertTrue(percent >= 85, "$percent % of $rate B/s in the third second")
                    } finally {
                        rig.close()
                    }
                }
            }
        }

    /**
     * Two uploads over one line of 5 MB/s whose queue holds 5 ms of it, one on a host whose timers are late, one punctual. The late one
     * gets its part of the line (without the patch it got 33 % of it at 1.2 ms and 7 % at 5 ms), and the punctual one keeps its own, with
     * no more loss than a line shared by two punctual ones may show.
     */
    @Test
    fun aLateSenderAndAPunctualOneShareALineWithAShallowQueue() =
        recordedTest {
            skipOnMissingNativeLib(PacerBurstTests::class) {
                for (late in listOf(1_200.microseconds, 5.milliseconds)) {
                    val (lateOne, punctual) = shared(late)
                    val told = "timers $late late: $lateOne, punctual: $punctual"
                    println("[shared line] $told")
                    assertTrue(lateOne.percent >= 40, told)
                    assertTrue(punctual.percent >= 35, told)
                    assertTrue(lateOne.lostPerMille <= 5 && punctual.lostPerMille <= 5, told)
                }
            }
        }

    /** The most bytes the client sent at one moment in the round trip after [held] of not running, on a line it had filled. */
    private suspend fun burstAfter(
        held: Duration,
        rate: Long,
    ): Int {
        val rig = PacedFlows(ONE_WAY, rate)
        try {
            val flow = rig.open(env, options(), late = ZERO)
            rig.run(1_000.milliseconds)
            assertTrue(flow.got > rate / 2, "the line was not full before: ${flow.got} bytes in a second")
            flow.heldUntil = rig.now + held.inWholeNanoseconds
            rig.run(1_000.milliseconds + held + ONE_WAY * 2)
            val turns = flow.sent.filter { it.at >= flow.heldUntil }.groupBy { it.at }
            return turns.values.maxOf { turn -> turn.sumOf { it.bytes } }
        } finally {
            rig.close()
        }
    }

    private data class Part(
        val percent: Long,
        val lostPerMille: Double,
    )

    /** What the late flow and the punctual one got of the line from the first second to the fourth: the mean of either one opening first. */
    private suspend fun shared(late: Duration): Pair<Part, Part> {
        val got = LongArray(2)
        val sent = IntArray(2)
        val lost = IntArray(2)
        for (lateFirst in listOf(true, false)) {
            val rig = PacedFlows(ONE_WAY, FAST, queueBytes = FAST / 200)
            try {
                val lates = if (lateFirst) listOf(late, ZERO) else listOf(ZERO, late)
                val opened = lates.map { rig.open(env, options(), it) }
                val flows = if (lateFirst) opened else opened.reversed()
                rig.run(1_000.milliseconds)
                val before = flows.map { Triple(it.got, it.sent.size, it.lost) }
                rig.run(4_000.milliseconds)
                for ((n, flow) in flows.withIndex()) {
                    got[n] += flow.got - before[n].first
                    sent[n] += flow.sent.size - before[n].second
                    lost[n] += flow.lost - before[n].third
                }
            } finally {
                rig.close()
            }
        }
        val parts = List(2) { Part(got[it] * 100 / (FAST * 3 * 2), lost[it] * 1_000.0 / sent[it]) }
        return parts[0] to parts[1]
    }

    private fun options(): QuicClientOptions =
        migrationSimOptions()
            .withCongestionControl(CongestionControl.Bbr2)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withMaxUdpPayloadSize(DATAGRAM.bytes)
            .withFlowControl(FlowControl.Default.withInitialMaxData(WINDOW.bytes).withInitialMaxStreamDataBidiRemote(WINDOW.bytes))

    private companion object {
        const val DATAGRAM = 1_200
        const val INITIAL_WINDOW = 10L * DATAGRAM

        /** The most 2 ms of a rate may come to. */
        const val MOST_BURST = 64L * 1024

        /** BBR probes with 1.25 times its rate. */
        const val PROBE_PERCENT = 125
        const val FAST = 5_000_000L
        const val WINDOW = 8_000_000
        val ONE_WAY = 10.milliseconds
    }
}
