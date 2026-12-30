package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A session ticket that is already in the client's quiche in the serve that completes its handshake is handed up, as
 * one that arrives later is. A server may send its NewSessionTicket in its first flight (picoquic does, at 0.5-RTT),
 * so the datagram that completes the client's handshake can carry it.
 */
class TicketAtCompletionVirtualTests {
    /** quiche as a client whose server's ticket came with the flight that completes its handshake. */
    private class TicketWithCompletion(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        override fun connIsEstablished(conn: QuicheConn): Boolean = real.connIsEstablished(conn) && real.connSession(conn, 0L, 0) > 0
    }

    @Test
    fun aTicketPresentWhenTheHandshakeCompletesIsHandedUp() =
        VirtualPair.with(options, clientApi = ::TicketWithCompletion) { pair ->
            pair.runFor(100.milliseconds)
            assertIs<QuicSessionTicketState.Issued>(
                pair.client.connection.sessionTicket.value,
                "the ticket quiche held at the completion never reached the connection",
            )
        }

    private companion object {
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
