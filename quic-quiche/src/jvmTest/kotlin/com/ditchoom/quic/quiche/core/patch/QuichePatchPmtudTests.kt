package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.core.edge.DatagramSize
import com.ditchoom.quic.quiche.core.edge.sizedBy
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
 * Regression guards for `0065-pmtud-waits-for-bulk.patch`, on a real quiche pair under both recovery implementations the
 * patch reaches: a path sends its first PMTU probe once it has sent twenty probes' worth of bytes, sizes its
 * datagrams and its congestion window by 1200 bytes until a probe is acknowledged, and is never grown by a probe the
 * path lost.
 */
class QuichePatchPmtudTests {
    private val env = jvmMigrationSimEnv()

    /** CUBIC is quiche's `congestion` recovery, BBR2 its `gcongestion` one. */
    private val recoveries = listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)

    /**
     * A handshake, a request and a reply: neither end sends a datagram over 1200 bytes, however long the connection
     * then idles. Red without the patch's `self.released &&`: each end's probe leaves once its handshake is confirmed.
     */
    @Test
    fun aPathThatSentLittleSendsNoProbe() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery)) { pair, wire ->
                    wire.untilIdle()
                    assertTrue(pair.confirmed(pair.client), "$recovery: the handshake is confirmed")
                    assertEquals(7, pair.streamSend(pair.client, STREAM, "request", fin = true))
                    wire.untilIdle()
                    assertEquals("request" to true, pair.readText(pair.server, STREAM))
                    assertEquals(5, pair.streamSend(pair.server, STREAM, "reply", fin = true))
                    wire.untilIdle()
                    assertEquals("reply" to true, pair.readText(pair.client, STREAM))
                    assertEquals(emptyList(), wire.fromClient.filter { it > SMALLEST }, "$recovery: the client's datagrams over 1200")
                    assertEquals(emptyList(), wire.fromServer.filter { it > SMALLEST }, "$recovery: the server's datagrams over 1200")
                    assertEquals(SMALLEST.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the client's PMTU")
                }
            }
        }

    /**
     * The first datagram a server sends once the client's Finished arrives is no probe, and confirms the client's
     * handshake by itself: HANDSHAKE_DONE waits behind nothing. Red without the patch's `self.released &&`: the server's
     * probe is that first datagram.
     */
    @Test
    fun theServersFirstDatagramAfterTheFinishedConfirmsTheClient() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery)) { pair, _ ->
                    pair.handshakeUpToTheClientsFinished(ONE_WAY)
                    pair.deliver(pair.sends(pair.client), pair.server)
                    assertTrue(pair.established(pair.server), "$recovery: the server completed its handshake")
                    val flight = pair.sends(pair.server)
                    assertTrue(flight.isNotEmpty(), "$recovery: the server answers the Finished")
                    val sizes = flight.map { it.bytes.size }
                    assertTrue(sizes.first() <= SMALLEST, "$recovery: the server's datagrams after the Finished are $sizes")
                    pair.deliver(flight.take(1), pair.client)
                    assertTrue(pair.confirmed(pair.client), "$recovery: the first of $sizes confirms the client")
                }
            }
        }

    /**
     * A bulk upload: the client's first datagram over 1200 bytes is one probe of the configured size, sent once the
     * path has carried twenty times that size; its acknowledgement grows the datagrams to it. The server, sending only
     * acknowledgements, never probes. Red without the patch: the probe is the client's first datagram after confirmation.
     */
    @Test
    fun aBulkSenderProbesOnceItHasSentTwentyProbesWorthAndGrowsWhenTheProbeIsAcknowledged() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery)) { pair, wire ->
                    wire.untilIdle()
                    assertEquals(BULK, wire.upload(BULK), "$recovery: the server read the upload")
                    wire.untilIdle()
                    val first = wire.fromClient.indexOfFirst { it > SMALLEST }
                    assertTrue(first >= 0, "$recovery: the client probed")
                    assertEquals(CONFIGURED, wire.fromClient[first], "$recovery: the probe is of the configured size")
                    val before = wire.fromClient.take(first).sum()
                    assertTrue(before >= PROBE_AFTER, "$recovery: the probe left after $before bytes, under $PROBE_AFTER")
                    val grown = wire.fromClient.drop(first + 1).count { it == CONFIGURED }
                    assertTrue(grown >= 10, "$recovery: $grown datagrams of the configured size followed the probe")
                    assertEquals(CONFIGURED.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the client's PMTU")
                    assertEquals(emptyList(), wire.fromServer.filter { it > SMALLEST }, "$recovery: the server's datagrams over 1200")
                }
            }
        }

    /**
     * A bulk upload over a link that carries 1200 bytes and no more: every byte arrives, and the only larger datagrams
     * are the probes the search sends, three a size. A probe that is not acknowledged never grows the datagrams.
     */
    @Test
    fun aProbeThePathLosesNeverGrowsTheDatagrams() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery), carries = { it <= SMALLEST }) { pair, wire ->
                    wire.untilIdle()
                    assertEquals(BULK, wire.upload(BULK), "$recovery: the server read the upload")
                    wire.untilIdle()
                    val probes = wire.fromClient.count { it > SMALLEST }
                    assertTrue(probes in 1..MOST_PROBES, "$recovery: $probes datagrams over 1200, more than a search's probes")
                    assertEquals(SMALLEST.toLong(), pair.firstPath(pair.client).pmtu, "$recovery: the client's PMTU")
                }
            }
        }

    /**
     * While probing waits, the congestion window counts the 1200-byte datagrams the path sends: twelve of them under a
     * probed endpoint's options. Red without the patch's size update (twelve of the configured size), and without the
     * probed options' window (ten of 1200).
     */
    @Test
    fun aProbedEndpointsFirstWindowIsTwelveDatagramsOf1200() =
        recordedTest {
            for (recovery in recoveries) {
                staged(migrationSimOptions().withCongestionControl(recovery).sizedBy(DatagramSize.Probed)) { pair, _ ->
                    val hello = pair.sends(pair.client)
                    assertEquals(12L * SMALLEST, pair.firstPath(pair.client).cwnd, "$recovery: the client's window")
                    pair.deliver(hello, pair.server)
                    pair.sends(pair.server)
                    assertEquals(12L * SMALLEST, pair.firstPath(pair.server).cwnd, "$recovery: the server's window")
                }
            }
        }

    /**
     * While probing waits, a DATAGRAM frame of the length quiche reports writable fits the 1200-byte datagrams the path
     * sends, and arrives. Red without the patch's size update: quiche reports the configured size's room, takes the
     * frame, and never sends it.
     */
    @Test
    fun aDatagramFrameOfTheWritableLengthIsCarriedWhileProbingWaits() =
        recordedTest {
            for (recovery in recoveries) {
                staged(probed(recovery).withDatagrams(DatagramSupport.Enabled())) { pair, wire ->
                    wire.untilIdle()
                    val room = pair.datagramRoom(pair.client)
                    assertTrue(room in 1..SMALLEST, "$recovery: the writable length is $room")
                    assertEquals(room, pair.datagramSend(pair.client, room))
                    wire.untilIdle()
                    assertEquals(room, pair.datagramReceived(pair.server), "$recovery: the frame arrived")
                }
            }
        }

    private fun probed(recovery: CongestionControl): QuicClientOptions =
        migrationSimOptions().withCongestionControl(recovery).withPmtuDiscovery(PmtuDiscovery.Probing)

    private suspend fun staged(
        options: QuicClientOptions,
        carries: (Int) -> Boolean = { true },
        body: (QuichePairByHand, Wire) -> Unit,
    ) {
        val pair = QuichePairByHand.open(env, options)
        try {
            body(pair, Wire(pair, carries))
        } finally {
            pair.close()
        }
    }

    /** The pair's link: [ONE_WAY] each way, carrying the datagrams whose size [carries] holds for, recording every size sent. */
    private class Wire(
        private val pair: QuichePairByHand,
        private val carries: (Int) -> Boolean,
    ) {
        val fromClient = ArrayList<Int>()
        val fromServer = ArrayList<Int>()

        /** One round trip; whether either end sent. */
        fun round(): Boolean {
            val toServer = pair.sends(pair.client)
            pair.elapse(ONE_WAY)
            pair.deliver(toServer.filter { carries(it.bytes.size) }, pair.server)
            val toClient = pair.sends(pair.server)
            pair.elapse(ONE_WAY)
            pair.deliver(toClient.filter { carries(it.bytes.size) }, pair.client)
            toServer.mapTo(fromClient) { it.bytes.size }
            toClient.mapTo(fromServer) { it.bytes.size }
            return toServer.isNotEmpty() || toClient.isNotEmpty()
        }

        /** Round trips until neither end sends, a second of idling included: every timer the exchange armed has fired. */
        fun untilIdle() {
            repeat(ROUNDS) {
                if (!round()) {
                    pair.elapse(1.seconds)
                    if (!round()) return
                }
            }
            error("the pair was still exchanging datagrams after $ROUNDS rounds")
        }

        /** The client writes [bytes] on [STREAM] as its window allows; how many of them the server read. */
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
        const val SMALLEST = 1200
        const val CONFIGURED = 1452
        const val PROBE_AFTER = 20 * CONFIGURED
        const val BULK = 256 * 1024
        const val CHUNK = 16 * 1024
        const val ROUNDS = 2000

        /** Three probes a size, over the eight sizes a binary search between 1200 and 1452 visits. */
        const val MOST_PROBES = 24
    }
}
