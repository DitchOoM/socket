package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.session.QuicSessionTicketState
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
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(30.seconds),
            )
    }
}
