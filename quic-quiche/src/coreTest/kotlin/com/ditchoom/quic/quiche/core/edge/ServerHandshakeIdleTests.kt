package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A server connection whose handshake timed out before it completed, while its client never heard from it, leaves a
 * client that is still trying: it retransmits its Initial, to its first destination id, on its own backoff, which can
 * outlast the server's idle timeout. The server takes that Initial again, under the id it picked before, so the client,
 * which never heard the first one, sees one server. Interop run 48947233179 (s2n-quic client, handshakecorruption): the
 * client's ClientHello spanned two Initials, the simulator corrupted both and all four of the server's acknowledgements,
 * the client's probes repeated only the first half, and the server idled out at 30 s; the next Initial found the ended id
 * and started nothing, and a later one a second server id ("Expected 50 handshakes. Got: 51"). Real quiche both ends,
 * one virtual clock.
 */
class ServerHandshakeIdleTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(CLIENT_IDLE) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            // As s2n-quic's client: no deadline of its own, and probes on RFC 9002's backoff, which outgrows the server's idle timeout.
            .withHandshakePolicy(HandshakePolicy.UntilClosed)
            .withHandshakePacing(HandshakePacing.Rfc9002)

    @Test
    fun aClientStillRetryingAfterTheServerTimedOutItsHandshakeIsServedUnderTheSameServerId() =
        VirtualPair.with(
            options,
            start = PairStart.Started,
            serverOptions = { it.withIdleTimeout((IdleTimeout.After.of(SERVER_IDLE) as IdleTimeout.After.Made.Ok).timeout) },
            // Nothing the server sends reaches the client: it never learns the server's id and keeps retransmitting.
            network = { impair(End.Client) { drop(probability = 1.0) } },
        ) { pair ->
            pair.runUntil(within = CLIENT_IDLE) { pair.server.counts.accepted >= 1 && pair.server.parts.connections == 0 }
            val timedOut = pair.now()
            pair.link.impair(End.Client, FaultSchedule.CLEAN)

            pair.runUntil(within = CLIENT_IDLE) { pair.client.connection.state.value is ConnectionPhase.Established }

            val sent = pair.sentBy(End.Server)
            val ids = sent.mapNotNull { longHeaderScid(it.bytes) }.toSet()
            assertEquals(
                1,
                ids.size,
                "the server answered one client attempt under one id: ${ids.joinToString()} " +
                    "(${sent.size} datagrams, the first connection timed out at ${timedOut / 1_000_000} ms)",
            )
            assertEquals(2L, pair.server.counts.accepted, "the client's retransmitted Initial started the connection again")
        }

    /** The source connection id of a datagram's first packet when it is a long header, as hex; null for a short header. */
    private fun longHeaderScid(datagram: ByteArray): String? {
        if (datagram.isEmpty() || datagram[0].toInt() and LONG_HEADER == 0) return null
        val dcidLength = datagram[DCID_LENGTH_AT].toInt() and BYTE
        val scidLengthAt = DCID_LENGTH_AT + 1 + dcidLength
        val scidLength = datagram[scidLengthAt].toInt() and BYTE
        return datagram
            .copyOfRange(scidLengthAt + 1, scidLengthAt + 1 + scidLength)
            .joinToString("") { (it.toInt() and BYTE).toString(HEX).padStart(2, '0') }
    }

    private companion object {
        val CLIENT_IDLE = 120.seconds
        val SERVER_IDLE = 5.seconds
        const val LONG_HEADER = 0x80
        const val DCID_LENGTH_AT = 5
        const val BYTE = 0xFF
        const val HEX = 16
    }
}
