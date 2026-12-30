package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.PathSilence
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A client's silence watch allocates nothing: not per sample of the active path, not per arrival, not per wake it
 * offers, and not when a run grows, is declared and is answered, since each state is the watch's own object filled in
 * place. The backend's read of the active path allocates nothing either, on whichever binding `-PquicheJvmBackend` chose.
 */
class PathSilenceAllocationTests {
    @Test
    fun aSampleAnArrivalAndAWakeAllocateNothing() {
        val api = StubQuicheApi()
        // One table per expiry count, made up front: the stub hands back what it holds.
        val paths = Array(EXPIRIES + 1) { listOf(pathStats(it.toLong())) }
        api.pathStats = paths[0]
        val cell = PathNewsCell()
        val silence = PathSilence(silenceFactsOf(api), SilenceRule(Silence.On, Span(CAP), cell, AS_MEANT))
        val sink = WakeSink()
        silence.baseline()
        var now = 0L
        var declared = 0

        fun cycle() {
            // A run builds expiry by expiry, is judged at each, wakes for its floor, is declared, and an arrival answers it.
            for (expiry in 1..EXPIRIES) {
                api.pathStats = paths[expiry]
                now += STEP
                silence.sample(Nanos(now))
                silence.verdict(Nanos(now))
                silence.offerWake(sink, 1)
                sink.reset()
                silence.unrecorded()
            }
            if (cell.read() is PathNews.Silent) declared++
            now += STEP
            silence.answered(Nanos(now))
            silence.handed(Nanos(now), data = now, pings = 0L)
            silence.probe(Nanos(now), 1, 0L)
            silence.unrecorded()
            // quiche's counter starts again from zero on a path at a new index: a baseline, not a delta.
            api.pathStats = paths[0]
            silence.sample(Nanos(now))
        }
        repeat(WARM_UP) { cycle() }
        val bytes = measured { repeat(PER_ROUND) { cycle() } }
        println(
            "[core silence watch allocation] %.2f B per cycle of %d samples, a verdict and an answer".format(bytes / PER_ROUND, EXPIRIES),
        )
        assertEquals(WARM_UP + CYCLES, declared, "every cycle's run was declared")
        assertTrue(bytes / PER_ROUND < 1.0, "the silence watch allocated %.2f B per cycle".format(bytes / PER_ROUND))
    }

    @Test
    fun theBackendsReadOfTheActivePathAllocatesNothing() =
        recordedBlocking {
            val env = jvmMigrationSimEnv()
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished(30.milliseconds)
                var sum = 0L
                repeat(WARM_UP) { sum += env.api.connActivePathProbes(pair.client) }
                val bytes = measured { repeat(PER_ROUND) { sum += env.api.connActivePathProbes(pair.client) } }
                println("[core active path read allocation] %.2f B per read on %s".format(bytes / PER_ROUND, env.api::class.simpleName))
                assertTrue(sum >= 0L, "the client has an active path")
                assertTrue(bytes / PER_ROUND < 1.0, "a read of the active path allocated %.2f B".format(bytes / PER_ROUND))
            } finally {
                pair.close()
            }
        }

    /** The smallest of [ROUNDS] rounds of [block] (each a [PER_ROUND] of cycles): what it allocates every time it runs. */
    private inline fun measured(block: () -> Unit): Double = AllocationWindows.smallestOf(ROUNDS, block).toDouble()

    private companion object {
        const val EXPIRIES = 4
        const val ROUNDS = 4
        const val STEP = 1_000_000_000L
        const val CAP = 30_000_000_000L
        const val WARM_UP = 20_000
        const val CYCLES = 20_000
        const val PER_ROUND = CYCLES / ROUNDS

        fun pathStats(probes: Long) =
            QuicPathStats(
                local = PeerKey.Unknown,
                remote = PeerKey.Unknown,
                validationState = 0,
                active = true,
                recv = 0,
                sent = 0,
                lost = 0,
                retrans = 0,
                totalPtoCount = probes,
                rtt = Duration.ZERO,
                minRtt = Duration.ZERO,
                maxRtt = Duration.ZERO,
                rttvar = Duration.ZERO,
                cwnd = 0,
                sentBytes = 0,
                recvBytes = 0,
                lostBytes = 0,
                streamRetransBytes = 0,
                pmtu = 0,
                deliveryRate = 0,
            )
    }
}
