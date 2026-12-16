package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicWireConnectionId
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Two connections alive at once can be told apart: a connection's [com.ditchoom.quic.QuicConnectionIdentity] is not
 * blank, does not change over the connection's life, and differs between concurrent connections. A consumer whose clients
 * all re-authenticated in lockstep could not say which log line belonged to which client without it. A real connection
 * answers a known wire id, and every backend of the platform must bind it for that to hold.
 */
class CoreConnectionIdentityTests {
    @Test
    fun concurrentConnectionsHaveDistinctStableSessionIds() =
        recordedBlocking {
            val served =
                serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), options, memory = leakedMemory()) { listener ->
                    val first = connect(listener.port)
                    val named = first.identity.session
                    val second = connect(listener.port)

                    assertTrue(named.hex.isNotBlank(), "a connection that cannot name itself leaves a log unanswerable")
                    assertEquals(named, first.identity.session, "the session id is stable for the connection's whole life")
                    val wire = assertIs<QuicWireConnectionId.Known>(first.identity.wire, "a real connection reports the wire id")
                    assertTrue(wire.hex.isNotBlank(), "Known means a backend read a connection id")
                    assertNotEquals(
                        named,
                        second.identity.session,
                        "two concurrent connections report one session id, so a log cannot tell them apart",
                    )
                    first.close(QuicCloseChoice.Immediate())
                    second.close(QuicCloseChoice.Immediate())
                }
            assertIs<QuicServe.Serving<Unit>>(served)
            Unit
        }

    private suspend fun connect(port: Int): QuicConnection {
        val peer = QuicPeer.Candidates(listOf(QuicCandidate(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")
        return assertIs<QuicConnect.Connected<QuicConnection>>(
            connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), WAIT),
        ).value
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
        val options =
            com.ditchoom.quic
                .QuicOptions(
                    applicationProtocols = listOf(ApplicationProtocol("test")),
                    peerVerification = PeerVerification.Skipped,
                    idleTimeout = IdleTimeout.After(10.seconds),
                )
    }
}
