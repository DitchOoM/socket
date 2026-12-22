package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * A server that refuses the transport parameters in a ClientHello (RFC 9000 §7.4) tells the client: quiche 0.30 closed at
 * once, writing nothing, because `recv_count` (the packets processed whole) was 0 and, were it not, would have put the close
 * in a Handshake or 1-RTT packet that cannot be sealed as a connection's first (pn 0 repeats BoringCrypto's priming counter)
 * and that a client holding the Initial keys only cannot read. `0073-transport-param-error-is-closed.patch` counts the packet
 * that carried the parameters and `0074-first-close-is-initial.patch` writes the close in an Initial packet.
 */
class QuicheFirstPacketRefusedTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aClientHelloRefusedInTheFirstPacketIsAnsweredWithAnInitialClose() =
        recordedTest {
            // One stream more than RFC 9000 §18.2 allows.
            val pair = QuichePairByHand.open(env, configureClient = { env.api.configSetInitialMaxStreamsBidi(it, (1L shl 60) + 1) })
            try {
                val hello = pair.sends(pair.client)
                assertEquals(1, hello.size, "the ClientHello fits one datagram")
                pair.deliver(hello, pair.server)
                assertIs<QuicError.TransportParameterError>(env.api.connLocalError(pair.server), "the server's own reason")
                assertFalse(env.api.connIsClosed(pair.server), "the server closes after telling the client: ${pair.closed(pair.server)}")
                val reply = pair.sends(pair.server)
                // The close leaves first in an Initial packet the client can read; the 1-RTT copy a pre-confirmation close owes follows.
                assertEquals(listOf("Initial"), reply.first().packetTypes, "the first datagram is one Initial packet")
                pair.deliver(reply, pair.client)
                assertIs<QuicError.TransportParameterError>(
                    env.api.connPeerError(pair.client),
                    "the client was told: ${pair.closed(pair.client)}",
                )
            } finally {
                pair.close()
            }
        }
}
