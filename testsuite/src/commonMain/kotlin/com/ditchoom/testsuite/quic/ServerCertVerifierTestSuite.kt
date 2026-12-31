@file:OptIn(ExperimentalEncodingApi::class, InternalSocketApi::class)
@file:MustUseReturnValues

package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [ServerCertVerifier], against a real server on every quiche backend:
 *
 *  - the verifier is handed the server's **whole** chain, leaf first, as the server sent it;
 *  - a rejection fails the connect — [com.ditchoom.transport.Untrusted] with [TrustFailure.Chain] carrying
 *    the verifier's own reason — **before** the caller's block runs;
 *  - it is **additive**: a chain the platform's own validation refuses never reaches the verifier, so a verifier that
 *    answers Trusted cannot widen what is trusted.
 *
 * Members point at `quic/testcerts/two-cert-chain.crt` (`cert.crt`, then a second self-signed
 * certificate), served with `cert.key`, and hand over its text; the suite decodes the expected DER from that PEM itself,
 * independently of the code under test.
 */
abstract class ServerCertVerifierTestSuite {
    /** A server presenting the two certificates of `two-cert-chain.crt` as its chain. */
    abstract fun twoCertificateChainTlsConfig(): QuicTlsConfig

    /** The text of `two-cert-chain.crt`. */
    abstract fun twoCertificateChainPem(): String

    /** One connect to [endpoint] with no bound but [timeout]: the stack's own, not a runner's. */
    protected open suspend fun connectOneCandidate(
        endpoint: SocketAddress,
        serverName: String,
        options: QuicClientOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): Outcome<QuicConnection, Failure> =
        connectionScope {
            connectQuic(
                Quiche,
                Dial.Endpoints(endpoint, emptyList(), Host(serverName)),
                TEST_ALPN,
                options,
                transport.withConnectTimeout(timeout),
            )
        }

    // Split by markers rather than a regex: DOT_MATCHES_ALL is JVM-only, and this compiles for every target.
    private fun expectedChainDer(): List<ReadBuffer> =
        twoCertificateChainPem()
            .split("-----BEGIN CERTIFICATE-----")
            .drop(1)
            .map { block ->
                val base64 = block.substringBefore("-----END CERTIFICATE-----").filterNot { it.isWhitespace() }
                val der = Base64.Mime.decode(base64) // ByteArray — test code
                BufferFactory.deterministic().allocate(der.size.bytes).apply {
                    der.forEach { writeByte(it) }
                    resetForRead()
                }
            }

    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private fun options() =
        QuicClientOptions.Default
            .withCertificateCheck(
                QuicCertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    @Test
    fun theVerifierSeesTheWholeChainLeafFirst() =
        runQuicTest {
            wrapTestBody {
                withListener(twoCertificateChainTlsConfig(), options()) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        val expected = expectedChainDer()
                        var seenCount = -1
                        var seenMatches: List<Boolean> = emptyList()
                        var seenName = "not asked"
                        val verifying =
                            options().withCertificateCheck(
                                QuicCertificateCheck.VerifiersOnly.of(
                                    ServerCertVerifier { chain ->
                                        seenName = chain.serverName
                                        seenCount = chain.certificates.size
                                        seenMatches =
                                            chain.certificates.zip(expected) { got, want -> got.slice().contentEquals(want.slice()) }
                                        ServerCertVerdict.Trusted
                                    },
                                ),
                            )
                        var blockRan = false
                        val connect =
                            connectQuic(Quiche, Dial("127.0.0.1", listener.port), TEST_ALPN, verifying, within(10.seconds.scaled)) {
                                blockRan =
                                    true
                            }
                        assertNull(connect.failure(), "a Trusted verdict hands the connection over")
                        assertTrue(blockRan, "a Trusted verdict hands the connection to the caller")
                        assertEquals("127.0.0.1", seenName, "the verifier is told the name the connection asked for")
                        assertEquals(2, seenCount, "the whole chain, not just the leaf")
                        assertEquals(listOf(true, true), seenMatches, "leaf first, each byte-identical to the chain file")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun aRejectionFailsTheConnectBeforeTheBlockRuns() =
        runQuicTest {
            wrapTestBody {
                withListener(twoCertificateChainTlsConfig(), options()) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        var blockRan = false
                        var consulted = 0
                        val rejecting =
                            options().withCertificateCheck(
                                QuicCertificateCheck.VerifiersOnly.of(
                                    ServerCertVerifier {
                                        consulted++
                                        ServerCertVerdict.Rejected("not our key")
                                    },
                                ),
                            )
                        val connect =
                            connectQuic(Quiche, Dial("127.0.0.1", listener.port), TEST_ALPN, rejecting, within(10.seconds.scaled)) {
                                blockRan =
                                    true
                            }
                        val failed = assertIs<Untrusted>(connect.failure(), "a rejected server does not connect")
                        assertEquals<TrustFailure>(
                            TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier("not our key")),
                            failed.why,
                            "a verifier's rejection is answered with the verifier's own reason",
                        )
                        assertEquals(1, consulted, "the verifier was asked once")
                        assertFalse(blockRan, "a rejected server is never handed to the caller")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun aChainThePlatformRefusesNeverReachesTheVerifier() =
        runQuicTest {
            wrapTestBody {
                withListener(twoCertificateChainTlsConfig(), options()) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        var consulted = false
                        // verifyPeer on, default anchors: the self-signed test chain is not trusted, and a verifier that
                        // would trust anything must not get the chance to say so.
                        val additive =
                            options().withCertificateCheck(
                                QuicCertificateCheck.Required.Default.withVerifiers(
                                    listOf(
                                        ServerCertVerifier {
                                            consulted = true
                                            ServerCertVerdict.Trusted
                                        },
                                    ),
                                ),
                            )
                        val connect =
                            connectQuic(
                                Quiche,
                                Dial("127.0.0.1", listener.port),
                                TEST_ALPN,
                                additive,
                                within(10.seconds.scaled),
                            ) { }
                        assertIs<Untrusted>(connect.failure(), "the platform's own validation refuses a self-signed chain")
                        assertFalse(consulted, "the verifier narrows trust; it is never asked about a chain the platform refused")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * The post-handshake chain check is part of the handshake, so it spends the handshake's budget: a verifier that
     * never answers ends the connect as an unanswered handshake does, [com.ditchoom.transport.NotOpened] with a timeout, rather than
     * leaving a connect waiting on it forever. The platform trust store (Apple SecTrust) is consulted from the same place,
     * so it is bound the same way.
     */
    @Test
    fun aVerifierThatNeverAnswersEndsTheConnectAtTheHandshakeBudget() =
        runQuicTest {
            wrapTestBody {
                withListener(twoCertificateChainTlsConfig(), options()) { listener ->
                    // The server holds each connection, so nothing but the client's own check can end it.
                    val serving = launch { listener.serve { awaitEnd() } }
                    try {
                        val silent =
                            options().withCertificateCheck(
                                QuicCertificateCheck.VerifiersOnly.of(ServerCertVerifier { awaitCancellation() }),
                            )
                        val budget = 3.seconds.scaled
                        val outcome =
                            withTimeoutOrNull(budget + 10.seconds.scaled) {
                                connectOneCandidate(
                                    SocketAddress(IpAddress("127.0.0.1"), Port(listener.port.number)),
                                    "127.0.0.1",
                                    silent,
                                    TransportConfig.Default,
                                    budget,
                                )
                            }
                        assertTrue(outcome != null, "the connect was still waiting on the verifier 10 s after its $budget budget")
                        val failed = assertIs<NotOpened>(outcome.failure(), "a verifier that never answers does not connect")
                        assertIs<TransportFailure.Timeout>(failed.why, "the handshake's budget ended the connect")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }
}
