@file:OptIn(kotlin.time.ExperimentalTime::class, com.ditchoom.transport.tls.InsecureTlsApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePeerClose
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.RigClock
import com.ditchoom.quic.quiche.core.testing.currentThreadName
import com.ditchoom.quic.quiche.core.testing.platformPeerCertificates
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core client checks the server's certificate after the handshake and before the connect returns, as the 4.x engine
 * does: a leaf-hash pin, a [ServerCertVerifier], and a chain beside a pin. A refused server ends with the typed failure 4.x
 * raises and a CONNECTION_CLOSE carrying the TLS alert; a verifier never runs on the loop thread.
 */
class CorePeerVerificationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aClientPinnedToAnotherCertificateFailsTypedAndSendsBadCertificate() =
        recordedBlocking {
            mint().use { pinned ->
                mint().use { served ->
                    // What the server was told is read from its quiche, not from an offered connection: the client's close can
                    // reach the server with its Finished, and a connection that ends in the serve that completes its handshake
                    // is never offered.
                    val told = CompletableDeferred<QuicError>()
                    val quiche = platformQuicheApi()
                    val serverApi =
                        object : QuicheApi by quiche {
                            override fun connPeerClose(
                                conn: QuicheConn,
                                reasonOut: Long,
                                reasonCapacity: Int,
                            ): QuichePeerClose =
                                quiche.connPeerClose(conn, reasonOut, reasonCapacity).also { close ->
                                    if (close is QuichePeerClose.Transport) told.complete(close.error)
                                }
                        }
                    withMintedCoreServer(realClock, served, api = serverApi, onConnection = { awaitCancellation() }) { port ->
                        val failure =
                            assertIs<TrustFailure.Hash>(
                                refusedBy {
                                    connectCore(
                                        realClock,
                                        port,
                                        loops = loops,
                                        options =
                                            coreTestOptions.withCertificateCheck(
                                                CertificateCheck.ShortLivedCertificate.of(pinned.hash),
                                            ),
                                    )
                                },
                            )
                        val mismatch = assertIs<CertificateHashPinningFailure.HashMismatch>(failure.failure)
                        assertEquals(1, mismatch.pinnedCount)
                        assertTrue(mismatch.computedLeafHash.startsWith("sha-256:"), mismatch.computedLeafHash)
                        assertEquals<QuicError>(
                            QuicError.CryptoError(BAD_CERTIFICATE),
                            withTimeout(10.seconds) { told.await() },
                            "the server is told why: CONNECTION_CLOSE with the bad_certificate alert",
                        )
                    }
                }
            }
        }

    @Test
    fun aClientPinnedToTheServedCertificateConnects() =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { awaitCancellation() }) { port ->
                    val client =
                        connectCore(
                            realClock,
                            port,
                            loops = loops,
                            options =
                                coreTestOptions.withCertificateCheck(
                                    CertificateCheck.ShortLivedCertificate.of(served.hash),
                                ),
                        )
                    assertIs<EdgeEnd.Open>(client.connection.end(), "a matching pin hands over an open connection")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aRejectingVerifierFailsTheConnectOffTheLoopThread() =
        recordedBlocking {
            mint().use { served ->
                var verifiedOn = ""
                var leafMatched = false
                val rejecting =
                    ServerCertVerifier { chain ->
                        verifiedOn = currentThreadName()
                        leafMatched = bytesOf(chain.leaf).contentEquals(bytesOf(served.der()))
                        ServerCertVerdict.Rejected("not our key")
                    }
                withMintedCoreServer(realClock, served, onConnection = { awaitCancellation() }) { port ->
                    val failure =
                        assertIs<TrustFailure.Chain>(
                            refusedBy {
                                connectCore(
                                    realClock,
                                    port,
                                    loops = loops,
                                    options = coreTestOptions.withCertificateCheck(CertificateCheck.VerifiersOnly.of(rejecting)),
                                )
                            },
                        )
                    assertEquals<PeerCertificateRejection>(
                        PeerCertificateRejection.RejectedByVerifier("not our key"),
                        failure.rejection,
                    )
                    assertTrue(leafMatched, "the verifier is handed the served leaf")
                    assertTrue(verifiedOn.isNotEmpty(), "the verifier ran")
                    assertFalse(verifiedOn.startsWith(LOOP_THREAD), "a verifier is user code and never runs on the loop: $verifiedOn")
                }
            }
        }

    @Test
    fun aTrustingVerifierHandsOverTheConnection() =
        recordedBlocking {
            mint().use { served ->
                var consulted = 0
                val trusting =
                    ServerCertVerifier { chain ->
                        consulted++
                        assertContentEquals(bytesOf(served.der()), bytesOf(chain.leaf))
                        ServerCertVerdict.Trusted
                    }
                withMintedCoreServer(realClock, served, onConnection = { awaitCancellation() }) { port ->
                    val client =
                        connectCore(
                            realClock,
                            port,
                            loops = loops,
                            options = coreTestOptions.withCertificateCheck(CertificateCheck.VerifiersOnly.of(trusting)),
                        )
                    assertEquals(1, consulted, "the verifier is consulted once, before the connect returns")
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** The certificates a check names and those a WebTransport session names beside it: the server's own has to be one of both. */
    @Test
    fun aSessionsHashesNeverWidenTheChecksOwn() =
        recordedBlocking {
            mint().use { served ->
                mint().use { other ->
                    withMintedCoreServer(realClock, served, onConnection = { awaitCancellation() }) { port ->
                        suspend fun connect(
                            check: CertificateHash,
                            session: CertificateHash,
                        ) = connectCore(
                            realClock,
                            port,
                            loops = loops,
                            options =
                                coreTestOptions
                                    .withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(check))
                                    .withSessionHashes(listOf(session)),
                        )
                        assertIs<TrustFailure.Hash>(refusedBy { connect(check = served.hash, session = other.hash) })
                        assertIs<TrustFailure.Hash>(refusedBy { connect(check = other.hash, session = served.hash) })
                        connect(check = served.hash, session = served.hash).connection.close(QuicError.NoError)
                    }
                }
            }
        }

    /** The names of a server are its subject alternative names (RFC 9525 section 2): a common name that fits is not one. */
    @Test
    fun aCommonNameIsNoServerName() =
        recordedBlocking {
            val served = TestIdentity("common-name")
            val listener =
                assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                    serveQuicOnCore(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        QuicTlsConfig.of(served.credentials),
                        coreTestOptions.forServer(),
                        memory = leakedMemory(),
                    ),
                ).value
            val serving = launch { listener.serve { awaitEnd() } }
            try {
                suspend fun connect(name: String): QuicConnect<Unit> =
                    connectQuicOnCore(
                        candidatesDial(listOf(SocketAddress(IpAddress("127.0.0.1"), Port(listener.port.number))), name),
                        coreTestOptions.withCertificateCheck(CertificateCheck.Required.Default.withRoots(served.anchors)),
                        TransportConfig.Default.leaked(),
                        10.seconds,
                    ) { }
                val refused = assertIs<QuicConnect.Failed>(connect("localhost"), "the common name alone was taken for the server's name")
                val chain = assertIs<TrustFailure.Chain>(assertIs<QuicConnectionEnd.Refused.Certificate.Theirs>(refused.end).refusal)
                assertEquals(ChainFault.NameMismatch, assertIs<PeerCertificateRejection.ChainNotVerified>(chain.rejection).verdict.fault)
            } finally {
                serving.cancel()
                listener.closeAll()
            }
        }

    @Test
    fun requireBothRefusesASelfSignedCertificateEvenWhenItsHashMatches() =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { awaitCancellation() }) { port ->
                    val requireBoth =
                        coreTestOptions
                            .withCertificateCheck(CertificateCheck.Required.Default)
                            .withSessionHashes(listOf(served.hash))
                    val outcome = runCatching { connectCore(realClock, port, loops = loops, options = requireBoth) }
                    outcome.onSuccess {
                        it.connection.close(QuicError.NoError)
                        fail("a chain and a pin accepted a self-signed certificate on a hash match alone")
                    }
                }
            }
        }

    private companion object {
        /** TLS `bad_certificate` (RFC 8446 §6.2). */
        const val BAD_CERTIFICATE = 42
    }
}

/** A fresh W3C-conformant self-signed certificate. */
internal suspend fun mint(): PeerCertificate =
    when (val support = platformPeerCertificates()) {
        is PeerCertificateSupport.Available -> support.mint()
        PeerCertificateSupport.Unavailable -> fail("the platform mints peer certificates on every platform the core runs on")
    }

internal fun bytesOf(buffer: com.ditchoom.buffer.ReadBuffer): ByteArray {
    val view = buffer.slice()
    return view.readByteArray(view.remaining())
}

/**
 * Serves [certificate] from a core server for the length of [body], which gets its port.
 */
internal suspend fun withMintedCoreServer(
    clock: RigClock,
    certificate: PeerCertificate,
    api: QuicheApi = platformQuicheApi(),
    onConnection: suspend kotlinx.coroutines.CoroutineScope.(CoreConnection) -> Unit,
    body: suspend (port: Int) -> Unit,
) {
    certificate.withIdentity { identity ->
        withCoreServer(clock, tls = QuicTlsConfig.of(identity), api = api, onConnection = onConnection) { server -> body(server.port) }
    }
}
