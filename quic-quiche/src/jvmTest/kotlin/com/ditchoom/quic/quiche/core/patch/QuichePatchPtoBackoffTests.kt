package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.NssKeyLog
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located
import com.ditchoom.quic.quiche.hexToBytes
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9002 §6.2.1: a client that is not yet certain the server validated its address does not reset its PTO backoff on
 * an acknowledgement in an Initial packet; every other acknowledgement resets it. The tests that follow stage the
 * acknowledgement on a real quiche pair with a virtual clock and read the backoff off the next timer: with it reset the
 * timer is due about one PTO from the probe still in flight, with it kept the timer is a multiple of that.
 */
class QuichePatchPtoBackoffTests {
    private val env = jvmMigrationSimEnv()

    /**
     * A server that acknowledges every Initial the client sends and never answers (kwik in quic-interop-runner
     * `handshakecorruption`, run 48104379075: 1404 packets in 60 s) must see the client's probes spread out, not a
     * probe every few round trips for as long as the handshake runs.
     *
     * The acknowledgements are sealed here with the Initial keys (RFC 9001 §5.2) from the client's own destination id,
     * because quiche's server never answers a client Initial with an acknowledgement alone.
     *
     * Red against a quiche built without `0051-client-pto-backoff-kept-until-address-validated.patch`.
     */
    @Test
    fun aClientAcknowledgedOnlyInInitialsKeepsBackingOffItsProbes() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val hello = pair.sends(pair.client)
                val initial =
                    QuicPacketOpener
                        .locate(
                            hello.first().bytes,
                            0,
                        ).first() as com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located.Long
                val serverKeys = QuicPacketOpener.initialKeys(initial.dcid).second
                val serverId = ByteArray(SERVER_ID_LENGTH) { (it + 1).toByte() }
                var sent = hello.size
                var acknowledgements = 0L
                var elapsed = Duration.ZERO
                val gaps = mutableListOf<Duration>()
                var last = Duration.ZERO

                fun acknowledgeEverythingSent() {
                    val ack = byteArrayOf(0x02) + varint(sent - 1L) + varint(0) + varint(0) + varint(sent - 1L)
                    val packet = QuicPacketOpener.sealInitial(initial.scid, serverId, acknowledgements++, ack, serverKeys)
                    pair.deliver(listOf(QuichePairByHand.Datagram(packet, hello.first().clientEndpoint)), pair.client)
                }
                pair.elapse(DEFAULT_PATH_LATENCY * 2)
                elapsed += DEFAULT_PATH_LATENCY * 2
                acknowledgeEverythingSent()
                while (elapsed < OBSERVED) {
                    val wait = pair.nextTimer(pair.client) ?: break
                    pair.elapse(wait)
                    elapsed += wait
                    val probes = pair.sends(pair.client)
                    if (probes.isEmpty()) continue
                    gaps += elapsed - last
                    last = elapsed
                    sent += probes.size
                    pair.elapse(DEFAULT_PATH_LATENCY * 2)
                    elapsed += DEFAULT_PATH_LATENCY * 2
                    acknowledgeEverythingSent()
                }
                assertTrue(
                    sent <= MOST_PROBES,
                    "a client whose Initials are acknowledged but never answered sent $sent packets in $elapsed; " +
                        "its PTO must back off (gaps $gaps)",
                )
            } finally {
                pair.close()
            }
        }

    /**
     * An acknowledgement in a Handshake packet tells a client the server validated its address (RFC 9002 §6.2.1), so it
     * resets the PTO backoff a lossy handshake built up.
     *
     * quiche's server discards its Handshake keys on the Finished and never acknowledges it, so the acknowledgement is
     * sealed here with the keys of the client's own key log, for the first of the second PTO's two probes.
     */
    @Test
    fun aHandshakeAcknowledgementResetsTheClientsPtoBackoff() =
        recordedTest {
            val dir = Files.createTempDirectory("pto-backoff").toFile()
            val pair = QuichePairByHand.open(env, configureClient = { env.api.configLogKeys(it) })
            try {
                val keyLog = File(dir, "client.keys")
                assertTrue(env.api.connSetKeylogPath(pair.client, keyLog.path), "keylog path accepted")
                pair.handshakeUpToTheClientsFinished()
                assertTrue(pair.sends(pair.client).any { "Handshake" in it.packetTypes }, "the client sends its Finished")
                pair.elapse(pair.nextTimer(pair.client)!!)
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the first PTO probes")
                pair.elapse(pair.nextTimer(pair.client)!!)
                val probes = pair.sends(pair.client).filter { "Handshake" in it.packetTypes }
                assertTrue(probes.size >= 2, "the second PTO sends two probes; it sent ${probes.map { it.packetTypes }}")

                val secrets = NssKeyLog.parse(keyLog.readText()).associate { it.label to it.secret.hexToBytes() }
                val suite = QuicPacketOpener.Suite.Aes128GcmSha256
                val long =
                    QuicPacketOpener.locate(probes.first().bytes, QUIC_ISSUED_CONN_ID_LEN).first {
                        it is Located.Long &&
                            it.type == QuicPacketOpener.LongType.Handshake
                    } as Located.Long
                val probed =
                    QuicPacketOpener
                        .open(
                            probes.first().bytes,
                            long,
                            QuicPacketOpener.keys(suite, secrets.getValue("CLIENT_HANDSHAKE_TRAFFIC_SECRET")),
                            -1,
                        ).packetNumber
                val ack = byteArrayOf(0x02) + varint(probed) + varint(0) + varint(0) + varint(0)
                val sealed =
                    QuicPacketOpener.sealHandshake(
                        dcid = long.scid,
                        scid = long.dcid,
                        packetNumber = PEER_PACKET_NUMBER,
                        payload = ack,
                        keys = QuicPacketOpener.keys(suite, secrets.getValue("SERVER_HANDSHAKE_TRAFFIC_SECRET")),
                    )
                pair.elapse(DEFAULT_PATH_LATENCY * 2)
                pair.deliver(listOf(QuichePairByHand.Datagram(sealed, 0)), pair.client)
                assertFalse(pair.confirmed(pair.client), "no HANDSHAKE_DONE arrived")
                pair.assertTimerNearOnePto(pair.client, "the Handshake acknowledgement reset the backoff")
            } finally {
                pair.close()
                dir.deleteRecursively()
            }
        }

    /** An acknowledgement in a 1-RTT packet of a confirmed client resets the PTO backoff. */
    @Test
    fun aOneRttAcknowledgementAfterHandshakeDoneResetsTheClientsPtoBackoff() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished()
                val finished = pair.sends(pair.client)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(finished, pair.server)
                val done = pair.sends(pair.server)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(done, pair.client)
                assertTrue(pair.confirmed(pair.client), "HANDSHAKE_DONE confirms the client")
                pair.settle()
                assertEquals(7, pair.streamSend(pair.client, QuicStreamId(0), "request", fin = true))
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the client sends its request")
                pair.elapse(pair.nextTimer(pair.client)!!)
                assertTrue(pair.sends(pair.client).isNotEmpty(), "the first PTO probes")
                pair.elapse(pair.nextTimer(pair.client)!!)
                val probes = pair.sends(pair.client)
                assertTrue(probes.size >= 2, "the second PTO sends two probes; it sent ${probes.map { it.packetTypes }}")
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(listOf(probes.first()), pair.server)
                val answer = pair.sends(pair.server)
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(answer, pair.client)
                pair.assertTimerNearOnePto(pair.client, "the 1-RTT acknowledgement reset the backoff")
            } finally {
                pair.close()
            }
        }

    /** A server's address is not in doubt (RFC 9002 §6.2.1), so any acknowledgement resets its PTO backoff. */
    @Test
    fun anAcknowledgementResetsAServersPtoBackoff() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                // The client's ClientHello and its probes arrive, so the server is not held to its amplification limit;
                // the server's flight and its first probes are lost.
                repeat(2) {
                    pair.deliver(pair.sends(pair.client), pair.server)
                    assertTrue(pair.sends(pair.server).isNotEmpty() || it == 0, "the server answers")
                    pair.elapse(pair.nextTimer(pair.server)!!)
                }
                pair.deliver(pair.sends(pair.client), pair.server)
                val probes = pair.sends(pair.server)
                assertTrue(probes.isNotEmpty(), "the server probes")
                // One reaches the client, which answers; only its Initial packet (the acknowledgement) reaches the server.
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(listOf(probes.first()), pair.client)
                val initials =
                    pair.sends(pair.client).filter { "Initial" in it.packetTypes }.map {
                        QuichePairByHand.Datagram(it.packet("Initial"), it.clientEndpoint)
                    }
                assertTrue(initials.isNotEmpty(), "the client acknowledges in an Initial packet")
                pair.elapse(DEFAULT_PATH_LATENCY)
                pair.deliver(initials, pair.server)
                pair.assertTimerNearOnePto(pair.server, "the acknowledgement reset the server's backoff")
            } finally {
                pair.close()
            }
        }

    /**
     * [conn]'s next timer is due within about one PTO of the path's own estimate (`rtt + 4 * rttvar`, RFC 9002 §6.2.1),
     * not the multiple a kept backoff makes of it: after two expiries that is four.
     */
    private fun QuichePairByHand.assertTimerNearOnePto(
        conn: com.ditchoom.quic.quiche.QuicheConn,
        what: String,
    ) {
        val due = nextTimer(conn) ?: error("$what: no timer is armed")
        val path = firstPath(conn)
        val onePto = path.rtt + path.rttvar * 4 + MAX_ACK_DELAY
        assertTrue(
            due <= onePto * 3 / 2,
            "$what: the next timer is due in $due; one PTO is $onePto (rtt ${path.rtt}, variation ${path.rttvar})",
        )
    }

    private fun varint(value: Long): ByteArray =
        when {
            value < 0x40 -> byteArrayOf(value.toByte())
            value < 0x4000 -> byteArrayOf((0x40 or (value shr 8).toInt()).toByte(), value.toByte())
            else -> byteArrayOf((0x80 or (value shr 24).toInt()).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
        }

    private companion object {
        const val SERVER_ID_LENGTH = 8

        /** Past every packet number the real server used, so the client reads this one as new. */
        const val PEER_PACKET_NUMBER = 100L
        val MAX_ACK_DELAY = 25.milliseconds
        val OBSERVED = 20.seconds

        /** RFC 9002 spaces the probes of a backed-off client out; the first PTO is about a second. */
        const val MOST_PROBES = 24
    }
}
