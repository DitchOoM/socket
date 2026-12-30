package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.StreamOpen
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.fold
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.edge.incomingStreamsOf
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Real-world **interop** smoke test: can our QUIC client complete a handshake with public,
 * production QUIC servers (different implementations + real CT-logged certs)? The local
 * [QuicHarnessIntegrationTests] proves the transport + data round-trip deterministically, but only
 * against our own `quic-echo` peer over a custom `"test"` ALPN — same quiche on both ends. This
 * covers what that can't: a different server stack (Cloudflare, Google, …) and real certificate
 * validation.
 *
 * Cross-platform on purpose (commonTest): the same check runs on every platform that has QUIC —
 * including Apple, where `verifyPeer` can't be disabled, so a successful connect here is also a
 * real-cert validation (the inverse of the private-CA -9808 harness gap, see issue #81).
 *
 * **Skip-on-unreachable, never flaky-fail.** Public endpoints / UDP-443 egress aren't guaranteed in
 * CI — so a connect that never reached a server is logged, not failed. A
 * successful connect logs `public QUIC OK <host>` (a CI audit can grep for it to confirm the client
 * was actually exercised); if *every* endpoint is skipped we log a single loud line so a silent
 * "no real validation happened" can be spotted. A server that answers and closes the handshake
 * ([QuicConnectionEnd.ByPeer]) refused us, and fails the test, as does a stream API misbehaving after
 * a real connection.
 *
 * Scope: **connect + handshake + stream open**; `Http3PublicEndpointInteropTests` makes requests.
 */
class QuicPublicEndpointInteropTests {
    private val endpoints =
        listOf(
            "cloudflare-quic.com" to 443,
            "www.google.com" to 443,
        )

    private val quicOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
            .withCertificateCheck(QuicCertificateCheck.Required.Default)
            // exercise real CT-logged cert validation, the production path
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            // An h3 client lets the server open its control and QPACK streams (RFC 9114 §6.2); www.google.com closes the
            // handshake of one that does not with PROTOCOL_VIOLATION, blaming the CRYPTO frame.
            .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(0u), unidirectional = H3_UNIDIRECTIONAL))
    private val connOptions = TransportConfig.Default.leaked().withBufferFactory(BufferFactory.deterministic())

    @Test
    fun offersTheUnidirectionalStreamsAnHttp3ServerMustBeAllowed() =
        recordedTest {
            val offered = incomingStreamsOf(quicOptions.incomingStreams, QuicRole.Client)
            val accepted = assertIs<IncomingStreams.Accept>(offered, "a client refusing every stream offers initial_max_streams_uni 0")
            assertTrue(accepted.unidirectional.streams >= H3_UNIDIRECTIONAL.streams, "RFC 9114 §6.2: at least three, offered $offered")
        }

    @Test
    fun connectsToPublicQuicEndpoints_orSkips() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                var connected = 0
                for ((host, port) in endpoints) {
                    // Reaching the block = QUIC + TLS handshake succeeded against a real, third-party server (and, where
                    // the platform validates, a real cert). A failure inside it is a real failure, not a skip.
                    val connect =
                        connectQuicOnCore(Dial(host, port), quicOptions, connOptions, 5.seconds) { connection ->
                            connection.openStream { this.id }.fold(
                                { id ->
                                    assertTrue(id.isClientInitiated, "$host: client-opened stream must be client-initiated")
                                    assertTrue(id.isBidirectional, "$host: openStream opens a bidirectional stream")
                                },
                                { why ->
                                    when (closedByItsApplication(why)) {
                                        PeerClose.ByItsApplication ->
                                            println("[QuicPublicEndpointInteropTests] $host:$port closed after its handshake — $why")
                                        PeerClose.NotSo -> throw AssertionError("$host: no stream: $why")
                                    }
                                },
                            )
                        }
                    when (connect) {
                        is QuicConnect.Connected -> {
                            connected++
                            println("[QuicPublicEndpointInteropTests] public QUIC OK $host:$port")
                        }
                        is QuicConnect.Failed -> {
                            // A server that answered and closed the handshake refused us: that is a failure, not a skip.
                            val end = connect.end
                            if (end is QuicConnectionEnd.Closed.ByPeer.Protocol ||
                                end is QuicConnectionEnd.Closed.ByPeer.App
                            ) {
                                throw AssertionError("$host:$port refused the handshake: $end")
                            }
                            println("[QuicPublicEndpointInteropTests] public QUIC SKIP $host:$port — $connect")
                        }
                        // Unreachable / no UDP egress / endpoint down — skip, log.
                        is QuicConnect.Refused, is QuicConnect.NotAllowed,
                        is QuicConnect.NoAllowedNetwork, is QuicConnect.NameNotResolved,
                        ->
                            println("[QuicPublicEndpointInteropTests] public QUIC SKIP $host:$port — $connect")
                    }
                }
                if (connected == 0) {
                    println(
                        "[QuicPublicEndpointInteropTests] ALL endpoints skipped — no public QUIC client validated " +
                            "(check UDP:443 egress / platform QUIC support)",
                    )
                }
            }
        }

    /** Whether a stream was not opened because the server's application closed the connection. */
    private enum class PeerClose { ByItsApplication, NotSo }

    /**
     * A server may close as soon as its handshake completes: cloudflare-quic.com's h3 edge closes a connection that has
     * sent it nothing but the handshake with application error 255, before the client's first stream is opened. The
     * handshake, and the certificate check on it, had passed.
     */
    private fun closedByItsApplication(why: StreamOpen.NotOpened): PeerClose =
        when (why) {
            is StreamOpen.NotOpened.ConnectionEnded -> {
                val end = why.end
                if (end is End.PeerClosed && end.code == EDGE_CLOSE) {
                    PeerClose.ByItsApplication
                } else {
                    PeerClose.NotSo
                }
            }
            StreamOpen.NotOpened.DeadlinePassed, is StreamOpen.NotOpened.Intercepted -> PeerClose.NotSo
        }

    private companion object {
        /** The close cloudflare-quic.com's edge sends a connection that has sent it nothing but the handshake. */
        val EDGE_CLOSE = QuicAppErrorCode(255)

        /** The control stream and QPACK's two: what an HTTP/3 endpoint must let its peer open (RFC 9114 §6.2). */
        val H3_UNIDIRECTIONAL = QuicStreamLimit(3u)
    }
}
