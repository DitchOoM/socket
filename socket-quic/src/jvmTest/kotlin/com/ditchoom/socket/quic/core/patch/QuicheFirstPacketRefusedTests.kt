package com.ditchoom.socket.quic.core.patch

import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A known quiche 0.30 limit, pinned so an upgrade that lifts it shows: a server that refuses the transport parameters in
 * a ClientHello (RFC 9000 §7.4) never tells the client, which ends at its own handshake bound. `Connection::close` marks
 * the connection closed while `recv_count`, the packets processed whole, is 0; and were it not, `write_pkt_type` would
 * put the close in a Handshake packet, which a client never sent the ServerHello cannot read. When this goes red, shrink
 * socket-http3/h3spec/expected-failures.txt.
 */
class QuicheFirstPacketRefusedTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aClientHelloRefusedInTheFirstPacketIsNotAnswered() =
        recordedTest {
            // One stream more than RFC 9000 §18.2 allows.
            val pair = QuichePairByHand.open(env, configureClient = { env.api.configSetInitialMaxStreamsBidi(it, (1L shl 60) + 1) })
            try {
                val hello = pair.sends(pair.client)
                assertEquals(1, hello.size, "the ClientHello fits one datagram")
                pair.deliver(hello, pair.server)
                assertIs<QuicError.TransportParameterError>(env.api.connLocalError(pair.server), "the server's own reason")
                assertTrue(env.api.connIsClosed(pair.server), "quiche closed at once: ${pair.closed(pair.server)}")
                assertEquals(0, pair.sends(pair.server).size, "and has nothing to send")
            } finally {
                pair.close()
            }
        }
}
