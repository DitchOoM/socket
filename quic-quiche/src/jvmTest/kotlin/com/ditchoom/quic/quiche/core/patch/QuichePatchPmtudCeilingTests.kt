package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guards for `0066-pmtud-probes-to-receive-ceiling.patch`, on a real quiche pair under both recovery
 * implementations: an endpoint that advertises its interface's ceiling probes for all of it at once, a path that
 * carries less falls back with no congestion event and no lost data, and no probe exceeds what the peer advertises.
 */
class QuichePatchPmtudCeilingTests {
    private val env = jvmMigrationSimEnv()

    /** CUBIC is quiche's `congestion` recovery, BBR2 its `gcongestion` one. */
    private val recoveries = listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)

    /**
     * Both ends advertise a 9000-byte MTU's ceiling and send 1350: the client's first probe asks for the whole ceiling,
     * its acknowledgement a round trip later grows the path to it, and the upload then fills it. Red without the
     * patch's `max`: the probe ceiling is the 1350-byte send size, and no datagram grows past it.
     */
    @Test
    fun theFirstProbeAsksForTheWholeCeilingAndOneRoundTripGrowsThePathToIt() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery), mapOf(QuicRole.Client to JUMBO, QuicRole.Server to JUMBO)) { pair, wire ->
                    wire.untilIdle()
                    assertEquals(BULK, wire.upload(BULK), "$recovery: the server read the upload")
                    val first = wire.fromClient.indexOfFirst { it > SENDS }
                    assertTrue(first >= 0, "$recovery: the client probed")
                    assertEquals(CEILING, wire.fromClient[first], "$recovery: the first probe asks for the whole ceiling")
                    // A round is one round trip: the probe out, its acknowledgement back.
                    val probeRound = wire.roundOf(first)
                    assertEquals(
                        probeRound,
                        wire.pmtuRounds.indexOfFirst { it == CEILING.toLong() },
                        "$recovery: grown by the probe's round trip",
                    )
                    val grown = wire.fromClient.drop(first + 1).count { it == CEILING }
                    assertTrue(grown >= 50, "$recovery: $grown datagrams of the ceiling followed the probe")
                    assertEquals(0L, pair.firstPath(pair.client).lost, "$recovery: packets lost")
                }
            }
        }

    /**
     * The interface says 9000 but the path carries a 1500-byte MTU: the ceiling probes are lost, the search settles at
     * what the path carries, every byte of the upload arrives, and no packet is counted lost: a lost probe is not
     * congestion (RFC 8899 §4.4, RFC 9000 §14.4). Under CUBIC, whose window falls only on a congestion event, the
     * window never shrinks; BBR2's follows its model, not losses, so only the loss count speaks for it.
     */
    @Test
    fun aCeilingThePathDropsFallsBackWithNoCongestionEventAndNoLostData() =
        recordedTest {
            for (recovery in recoveries) {
                staged(
                    probed(recovery),
                    mapOf(QuicRole.Client to JUMBO, QuicRole.Server to JUMBO),
                    carries = { it <= ETHERNET },
                ) { pair, wire ->
                    wire.untilIdle()
                    assertEquals(BULK, wire.upload(BULK), "$recovery: the server read the upload")
                    wire.untilIdle()
                    assertTrue(wire.fromClient.any { it == CEILING }, "$recovery: the ceiling was probed")
                    val pmtu = pair.firstPath(pair.client).pmtu
                    assertTrue(pmtu in (SENDS + 1)..ETHERNET.toLong(), "$recovery: the search settled at $pmtu")
                    assertEquals(0L, pair.firstPath(pair.client).lost, "$recovery: packets counted lost")
                    if (recovery is CongestionControl.Cubic) {
                        val shrank = wire.cwndRounds.zipWithNext().filter { (before, after) -> after < before }
                        assertEquals(emptyList(), shrank, "$recovery: the congestion window shrank")
                    }
                }
            }
        }

    /**
     * The client advertises the ceiling, the server 1350: the client never sends a datagram larger than the server
     * receives. Red without the patch's cap from the peer's transport parameters.
     */
    @Test
    fun noProbeIsLargerThanThePeerAdvertises() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery), mapOf(QuicRole.Client to JUMBO)) { pair, wire ->
                    wire.untilIdle()
                    assertEquals(BULK, wire.upload(BULK), "$recovery: the server read the upload")
                    wire.untilIdle()
                    assertEquals(emptyList(), wire.fromClient.filter { it > SENDS }, "$recovery: the client's datagrams over 1350")
                    assertEquals(SENDS.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the client's PMTU")
                }
            }
        }

    private fun probed(recovery: CongestionControl): QuicClientOptions =
        migrationSimOptions()
            .withCongestionControl(recovery)
            .withPmtuDiscovery(PmtuDiscovery.Probing)
            .withMaxUdpPayloadSize(SENDS.bytes)

    private suspend fun staged(
        options: QuicClientOptions,
        ceilings: Map<QuicRole, ReceiveCeiling>,
        carries: (Int) -> Boolean = { true },
        body: (QuichePairByHand, Wire) -> Unit,
    ) {
        val pair = QuichePairByHand.open(env, options, ceilings = ceilings)
        try {
            body(pair, Wire(pair, carries))
        } finally {
            pair.close()
        }
    }

    /** The pair's link: [ONE_WAY] each way, carrying what [carries] holds for, recording each size and each round's path. */
    private class Wire(
        private val pair: QuichePairByHand,
        private val carries: (Int) -> Boolean,
    ) {
        val fromClient = ArrayList<Int>()
        val fromServer = ArrayList<Int>()

        /** The client's datagram count after each round, its path's PMTU and congestion window. */
        private val sentByRound = ArrayList<Int>()
        val pmtuRounds = ArrayList<Long>()
        val cwndRounds = ArrayList<Long>()

        fun round(): Boolean {
            val toServer = pair.sends(pair.client)
            pair.elapse(ONE_WAY)
            pair.deliver(toServer.filter { carries(it.bytes.size) }, pair.server)
            val toClient = pair.sends(pair.server)
            pair.elapse(ONE_WAY)
            pair.deliver(toClient.filter { carries(it.bytes.size) }, pair.client)
            toServer.mapTo(fromClient) { it.bytes.size }
            toClient.mapTo(fromServer) { it.bytes.size }
            sentByRound.add(fromClient.size)
            val path = pair.firstPath(pair.client)
            pmtuRounds.add(path.pmtu)
            cwndRounds.add(path.cwnd)
            return toServer.isNotEmpty() || toClient.isNotEmpty()
        }

        /** The round the client's [index]th datagram left in. */
        fun roundOf(index: Int): Int = sentByRound.indexOfFirst { it > index }

        fun untilIdle() {
            repeat(ROUNDS) {
                if (!round()) {
                    pair.elapse(1.seconds)
                    if (!round()) return
                }
            }
            error("the pair was still exchanging datagrams after $ROUNDS rounds")
        }

        fun upload(bytes: Int): Int {
            var left = bytes
            var read = 0
            repeat(ROUNDS) {
                if (left > 0) left -= pair.streamSend(pair.client, STREAM, "x".repeat(minOf(left, CHUNK)), fin = false).coerceAtLeast(0)
                round()
                read += pair.readAll(pair.server, STREAM).first
                if (read == bytes) return read
            }
            return read
        }
    }

    private companion object {
        val STREAM = QuicStreamId(0)
        val ONE_WAY = 15.milliseconds
        const val SENDS = 1350

        /** A 9000-byte MTU less IPv4 and UDP headers. */
        const val CEILING = 8972
        val JUMBO = ReceiveCeiling.OfPath(CEILING)

        /** A 1500-byte MTU's IPv4 payload. */
        const val ETHERNET = 1472
        const val BULK = 1024 * 1024
        const val CHUNK = 64 * 1024
        const val ROUNDS = 4000
    }
}
