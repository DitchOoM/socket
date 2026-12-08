@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.quic.PlatformChainTrust
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.platformChainTrust
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.session.QuicSessionTicket
import com.ditchoom.socket.quic.trust.PeerCertificate
import com.ditchoom.socket.quic.trust.ServerCertVerdict
import com.ditchoom.socket.quic.trust.ServerCertVerifier
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A server that closes the moment its handshake completes, over a real loopback socket on every platform: the connect
 * returns the connection whether the close arrived before or after it, its first operation reports the peer's close,
 * and what the handshake settled stays readable. The server is checked against the certificates the handshake copied,
 * however long the check takes: a pinned or trusted one is returned, one that is not trusted still fails the connect,
 * and an early-data block runs only after the check passed.
 */
class CorePeerClosesAtOnceTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun theConnectReturnsAndTheFirstOperationReportsThePeersClose() =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    val pinned = coreTestOptions.copy(serverCertificateHashes = listOf(served.hash))
                    val connection = connectCore(port, loops = loops, options = pinned).connection
                    withTimeout(10.seconds) { connection.state.first { it is ConnectionPhase.Closed } }
                    val opened = assertFailsWith<QuicCloseException> { connection.openStream() }
                    assertEquals<QuicConnectionEnd>(QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(APP_CODE)), opened.end)
                    val accepted = assertFailsWith<QuicCloseException> { connection.acceptStream() }
                    assertEquals(opened.end, accepted.end)
                    assertEquals(ApplicationProtocol("test"), connection.applicationProtocol)
                    assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered), connection.resumption)
                }
            }
        }

    @Test
    fun aServerTheVerifierRefusesStillFailsTheConnectWhenItClosedAtOnce() =
        recordedBlocking {
            mint().use { served ->
                val refusing = ServerCertVerifier { ServerCertVerdict.Rejected("not ours") }
                withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    assertIs<ServerCertificateRefusal.Chain>(
                        refusedBy {
                            connectCore(port, loops = loops, options = coreTestOptions.copy(serverCertVerifiers = listOf(refusing)))
                        },
                    )
                }
            }
        }

    @Test
    fun aServerPinnedToAnotherCertificateStillFailsTheConnectWhenItClosedAtOnce() =
        recordedBlocking {
            mint().use { pinned ->
                mint().use { served ->
                    withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                        assertIs<ServerCertificateRefusal.Pin>(
                            refusedBy {
                                connectCore(
                                    port,
                                    loops = loops,
                                    options = coreTestOptions.copy(serverCertificateHashes = listOf(pinned.hash)),
                                )
                            },
                        )
                    }
                }
            }
        }

    @Test
    fun aVerifierStillCheckingWhenTheServersCloseArrivesDecidesTheConnect() =
        recordedBlocking {
            mint().use { served ->
                for (verdict in listOf<ServerCertVerdict>(ServerCertVerdict.Trusted, ServerCertVerdict.Rejected("not ours"))) {
                    val seen = EndSeen()
                    // The verifier answers only once the client received the server's CONNECTION_CLOSE and ended.
                    val waiting =
                        ServerCertVerifier {
                            seen.ended.await()
                            verdict
                        }
                    val options = coreTestOptions.copy(serverCertVerifiers = listOf(waiting), trace = seen.tracing)
                    withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                        when (verdict) {
                            is ServerCertVerdict.Trusted -> {
                                val connection = connectCore(port, loops = loops, options = options).connection
                                assertIs<EdgeEnd.Ended>(connection.end(), "the close landed while the server was being checked")
                                val opened = assertFailsWith<QuicCloseException> { connection.openStream() }
                                assertEquals<QuicConnectionEnd>(
                                    QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(APP_CODE)),
                                    opened.end,
                                )
                            }
                            is ServerCertVerdict.Rejected ->
                                assertIs<ServerCertificateRefusal.Chain>(refusedBy { connectCore(port, loops = loops, options = options) })
                        }
                    }
                }
            }
        }

    @Test
    fun anEarlyDataBlockRunsOnlyAfterTheServerPassedItsCheck() =
        recordedBlocking {
            mint().use { served ->
                var ran = false
                val streams = AtomicInt(0)
                val refusing = ServerCertVerifier { ServerCertVerdict.Rejected("not ours") }
                // Bytes that are not a ticket: quiche refuses them, so the block runs after the handshake, not as 0-RTT.
                val unusable =
                    QuicSessionTicket.restore(
                        BufferFactory.network().allocate(8).also { it.resetForRead() },
                        ApplicationProtocol("test"),
                    )
                val options =
                    coreTestOptions.copy(
                        serverCertVerifiers = listOf(refusing),
                        resumption =
                            QuicResumption.ResumeWithEarlyData(unusable) {
                                ran = true
                                openStream()
                                    .orFail()
                                    .send.seam
                                    .write(BufferFactory.network().allocate(4).also { it.resetForRead() })
                            },
                    )
                withMintedCoreServer(served, onConnection = {
                    it.acceptStream()
                    streams.incrementAndFetch()
                }) { port ->
                    assertIs<ServerCertificateRefusal.Chain>(refusedBy { connectCore(port, loops = loops, options = options) })
                    delay(CLOSE_LANDS)
                    assertFalse(ran, "the early-data block never ran against a server that failed its check")
                    assertEquals(0, streams.load(), "the server never saw a stream")
                }
            }
        }

    @Test
    fun aServerThePlatformStoreRefusesAfterTheHandshakeFailsTheConnectWhenItClosedAtOnce() =
        recordedBlocking {
            val storeChecks = coreTestOptions.copy(verifyPeer = true)
            val store =
                when (val trust = platformChainTrust(storeChecks)) {
                    // Only where the platform's store checks after the handshake (Apple's SecTrust on iOS, tvOS, watchOS).
                    is PlatformChainTrust.InHandshake -> return@recordedBlocking
                    is PlatformChainTrust.AfterHandshake -> trust
                }
            mint().use { served ->
                withMintedCoreServer(served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    val refused =
                        try {
                            assertIs<ServerCertificateRefusal.Chain>(refusedBy { connectCore(port, loops = loops, options = storeChecks) })
                        } catch (failed: AssertionError) {
                            throw AssertionError("${failed.message}; ${storeAlone(store, served)}", failed)
                        }
                    assertIs<ServerCertificateRejection.UntrustedBySystem>(refused.rejection, "a minted certificate no store trusts")
                }
            }
        }

    /** How long the platform's store takes over [served]'s chain on its own, outside any connect: a failure's evidence. */
    private suspend fun storeAlone(
        store: PlatformChainTrust.AfterHandshake,
        served: PeerCertificate,
    ): String {
        val started = TimeSource.Monotonic.markNow()
        return try {
            val verdict = withTimeout(STORE_ALONE_WITHIN) { store.evaluate(LOOPBACK, listOf(served.der())) }
            "the store alone answered the same chain $verdict in ${started.elapsedNow()}"
        } catch (_: TimeoutCancellationException) {
            "the store alone had not answered the same chain within $STORE_ALONE_WITHIN"
        }
    }

    private companion object {
        const val APP_CODE = 0x2AL
        const val LOOPBACK = "127.0.0.1"
        val CLOSE_LANDS = 300.milliseconds
        val STORE_ALONE_WITHIN = 20.seconds
    }
}
