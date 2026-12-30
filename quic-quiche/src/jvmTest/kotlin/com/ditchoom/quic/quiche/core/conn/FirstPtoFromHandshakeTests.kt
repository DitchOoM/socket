package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.NssKeyLog
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.QuichePairByHand.Datagram
import com.ditchoom.quic.quiche.core.inject.PacketNotOpened
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located
import com.ditchoom.quic.quiche.hexToBytes
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose client answers its flight with a Finished and no acknowledgement, as xquic does (interop run
 * 48196453543), completes its handshake with no RTT sample. JVM only: the Finished is re-sealed without its ACK frame,
 * from the client's key log.
 */
class FirstPtoFromHandshakeTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun theFirstPtoIsThreeRoundTripsAndDoubles() =
        unsampledServer { pair, _ ->
            val pto = ROUND_TRIP * 3 + MAX_ACK_DELAY
            assertPto(pto, pair)
            pair.elapse(pto, firing = listOf(pair.server))
            assertTrue(pair.sends(pair.server).isNotEmpty(), "the PTO's probes leave")
            assertPto(pto * 2, pair)
        }

    @Test
    fun aFinishedHeldByTheClientOnlyLengthensTheFirstPto() =
        unsampledServer(finishedHeld = 100.milliseconds) { pair, _ ->
            assertPto((ROUND_TRIP + 100.milliseconds) * 3 + MAX_ACK_DELAY, pair)
        }

    @Test
    fun aFinishedThatTookASecondLeavesTheRfcsFirstPto() =
        unsampledServer(finishedHeld = 1.seconds) { pair, _ -> assertPto(333.milliseconds * 3 + MAX_ACK_DELAY, pair) }

    @Test
    fun aShortHandshakeIsHeldToAFloor() =
        unsampledServer(oneWay = Duration.ZERO) { pair, _ -> assertPto(10.milliseconds * 3 + MAX_ACK_DELAY, pair) }

    @Test
    fun aLateFirstAcknowledgementDoesNotSetThePto() =
        unsampledServer { pair, first ->
            pair.elapse(15_600.milliseconds, firing = emptyList())
            pair.deliver(first, pair.client)
            pair.deliver(pair.sends(pair.client), pair.server)
            val data = pair.write()
            assertPto(ROUND_TRIP * 3 + MAX_ACK_DELAY, pair)
            // A prompt acknowledgement sets it, though the estimate still holds the late one.
            pair.acknowledge(data)
            pair.write()
            assertPto(ROUND_TRIP * 3 + MAX_ACK_DELAY, pair)
        }

    @Test
    fun aPromptFirstAcknowledgementSetsThePto() =
        unsampledServer(finishedHeld = 100.milliseconds) { pair, first ->
            pair.acknowledge(first)
            pair.write()
            assertPto(ROUND_TRIP * 3 + MAX_ACK_DELAY, pair)
        }

    /** The acknowledgement of the server's flight waited three seconds in a queue: a sample, but no round trip. The first prompt one after it sets the PTO. */
    @Test
    fun anAcknowledgementOfTheHandshakeThatCameLateDoesNotSetThePto() {
        for (congestion in listOf(CongestionControl.Bbr2, CongestionControl.Cubic())) {
            recordedTest {
                val pair = QuichePairByHand.open(env, migrationSimOptions().withCongestionControl(congestion))
                try {
                    pair.handshakeUpToTheClientsFinished()
                    val finished = pair.sends(pair.client)
                    pair.elapse(3.seconds, firing = emptyList())
                    pair.deliver(finished, pair.server)
                    assertTrue(pair.established(pair.server), "the Finished completes the server's handshake")
                    pair.acknowledge(pair.sends(pair.server))
                    pair.write()
                    assertPto(ROUND_TRIP * 3 + MAX_ACK_DELAY, pair)
                } finally {
                    pair.close()
                }
            }
        }
    }

    /** What the server sends of stream data it writes now. */
    private fun QuichePairByHand.write(): List<Datagram> {
        assertEquals(4, streamSend(server, QuicStreamId(3), "data", fin = false))
        return sends(server).also { assertTrue(it.isNotEmpty(), "the data leaves") }
    }

    /** The client acknowledges [datagrams], which the server has just sent, one round trip on. */
    private fun QuichePairByHand.acknowledge(datagrams: List<Datagram>) {
        elapse(DEFAULT_PATH_LATENCY, firing = emptyList())
        deliver(datagrams, client)
        val acknowledgement = sends(client)
        elapse(DEFAULT_PATH_LATENCY, firing = emptyList())
        deliver(acknowledgement, server)
        sends(server)
    }

    /** The server's next timer, from what it has just sent. */
    private fun assertPto(
        expected: Duration,
        pair: QuichePairByHand,
    ) {
        val pto = assertNotNull(pair.nextTimer(pair.server), "no timer: ${pair.closed(pair.server)}")
        assertTrue((pto - expected).absoluteValue <= 2.milliseconds, "the PTO is $pto, not $expected")
    }

    /** A server [oneWay] from its client, its handshake complete on a Finished held [finishedHeld], and what it then sent. */
    private fun unsampledServer(
        oneWay: Duration = DEFAULT_PATH_LATENCY,
        finishedHeld: Duration = Duration.ZERO,
        run: (QuichePairByHand, List<Datagram>) -> Unit,
    ) {
        for (congestion in listOf(CongestionControl.Bbr2, CongestionControl.Cubic())) {
            recordedTest {
                val dir = Files.createTempDirectory("first-pto").toFile()
                val options = migrationSimOptions().withCongestionControl(congestion)
                val pair = QuichePairByHand.open(env, options, configureClient = { env.api.configLogKeys(it) })
                try {
                    val keyLog = File(dir, "client.keys")
                    assertTrue(env.api.connSetKeylogPath(pair.client, keyLog.path), "keylog path accepted")
                    pair.handshakeUpToTheClientsFinished(oneWay)
                    val finished = pair.sends(pair.client)
                    pair.elapse(oneWay + finishedHeld, firing = emptyList())
                    val secrets = NssKeyLog.parse(keyLog.readText()).associate { it.label to it.secret.hexToBytes() }
                    val bare = withoutAck(finished, secrets.getValue("CLIENT_HANDSHAKE_TRAFFIC_SECRET"))
                    pair.deliver(listOf(bare), pair.server)
                    assertTrue(pair.established(pair.server), "the Finished completes the server's handshake")
                    run(pair, pair.sends(pair.server))
                } finally {
                    pair.close()
                    dir.deleteRecursively()
                }
            }
        }
    }

    /** The Handshake packet of [flight] that holds the Finished, with nothing else in it. */
    private fun withoutAck(
        flight: List<Datagram>,
        secret: ByteArray,
    ): Datagram {
        for (datagram in flight) {
            for (packet in QuicPacketOpener.locate(datagram.bytes, QUIC_ISSUED_CONN_ID_LEN).filterIsInstance<Located.Long>()) {
                if (packet.type != QuicPacketOpener.LongType.Handshake) continue
                for (suite in QuicPacketOpener.Suite.entries) {
                    val keys = QuicPacketOpener.keys(suite, secret)
                    val opened =
                        try {
                            QuicPacketOpener.open(datagram.bytes, packet, keys, -1)
                        } catch (_: PacketNotOpened) {
                            continue
                        }
                    val crypto = QuicPacketOpener.cryptoData(opened.payload)
                    if (crypto.isEmpty()) continue
                    val length = byteArrayOf((0x40 or (crypto.size shr 8)).toByte(), crypto.size.toByte())
                    val payload = byteArrayOf(CRYPTO, 0) + length + crypto
                    val sealed = QuicPacketOpener.sealHandshake(packet.dcid, packet.scid, opened.packetNumber, payload, keys)
                    return Datagram(sealed, datagram.clientEndpoint)
                }
            }
        }
        throw AssertionError("no Finished in ${flight.map { it.packetTypes }}")
    }

    private companion object {
        val ROUND_TRIP = DEFAULT_PATH_LATENCY * 2
        val MAX_ACK_DELAY = 25.milliseconds
        const val CRYPTO: Byte = 0x06
    }
}
