@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.PlatformChainTrust
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.platformChainTrust
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlinx.coroutines.TimeoutCancellationException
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
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server that closes the moment its handshake completes, over a real loopback socket on every platform: the connect
 * returns the connection whether the close arrived before or after it, its first operation reports the peer's close,
 * and what the handshake settled stays readable. The server is checked against the certificates the handshake copied,
 * however long the check takes: a pinned or trusted one is returned, one that is not trusted still fails the connect,
 * and an early-data block runs only after the check passed.
 */
class CorePeerClosesAtOnceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun theConnectReturnsAndTheFirstOperationReportsThePeersClose() =
        recordedBlocking {
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    val pinned = coreTestOptions.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(served.hash)))
                    val connection = connectCore(realClock, port, loops = loops, options = pinned).connection
                    withTimeout(10.seconds) { connection.state.first { it is ConnectionPhase.Closed } }
                    val opened = assertFailsWith<QuicCloseException> { connection.openStream() }
                    assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(APP_CODE)), opened.end)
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
                withMintedCoreServer(realClock, served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    assertIs<TrustFailure.Chain>(
                        refusedBy {
                            connectCore(
                                realClock,
                                port,
                                loops = loops,
                                options = coreTestOptions.withCertificateCheck(QuicCertificateCheck.VerifiersOnly.of(refusing)),
                            )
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
                    withMintedCoreServer(realClock, served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                        assertIs<TrustFailure.Pin>(
                            refusedBy {
                                connectCore(
                                    realClock,
                                    port,
                                    loops = loops,
                                    options =
                                        coreTestOptions.withCertificateCheck(
                                            QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(pinned.hash)),
                                        ),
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
                    val options =
                        coreTestOptions
                            .withCertificateCheck(
                                QuicCertificateCheck.VerifiersOnly.of(waiting),
                            ).withReplay(seen.capture)
                    withMintedCoreServer(realClock, served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                        when (verdict) {
                            is ServerCertVerdict.Trusted -> {
                                val connection = connectCore(realClock, port, loops = loops, options = options).connection
                                assertIs<EdgeEnd.Ended>(connection.end(), "the close landed while the server was being checked")
                                val opened = assertFailsWith<QuicCloseException> { connection.openStream() }
                                assertEquals<QuicConnectionEnd>(
                                    QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(APP_CODE)),
                                    opened.end,
                                )
                            }
                            is ServerCertVerdict.Rejected ->
                                assertIs<TrustFailure.Chain>(refusedBy { connectCore(realClock, port, loops = loops, options = options) })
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
                // Bytes that are not a ticket: they are not offered, so the block runs after the handshake, not as 0-RTT.
                val unusable =
                    QuicSessionTicket.restore(
                        BufferFactory.deterministic().allocate(8.bytes).also { it.resetForRead() },
                        ApplicationProtocol("test"),
                    )
                val options =
                    coreTestOptions
                        .withCertificateCheck(QuicCertificateCheck.VerifiersOnly.of(refusing))
                        .withResumption(
                            QuicResumption.ResumeWithEarlyData(unusable) {
                                ran = true
                                open()
                                    .orFail()
                                    .send.seam
                                    .write(BufferPool.io.allocate(4.bytes).also { it.resetForRead() })
                            },
                        )
                withMintedCoreServer(realClock, served, onConnection = {
                    it.acceptStream()
                    streams.incrementAndFetch()
                }) { port ->
                    assertIs<TrustFailure.Chain>(refusedBy { connectCore(realClock, port, loops = loops, options = options) })
                    // The moment the block would have run is a turn of the client's loop: every turn the loop had has run once it has
                    // stopped (its connections freed), so no wait on a clock is needed.
                    loops.stop().done.forEach { it.await() }
                    assertFalse(ran, "the early-data block never ran against a server that failed its check")
                    assertEquals(0, streams.load(), "the server never saw a stream")
                }
            }
        }

    @Test
    fun aServerThePlatformStoreRefusesAfterTheHandshakeFailsTheConnectWhenItClosedAtOnce() =
        recordedBlocking {
            val storeChecks = coreTestOptions.withCertificateCheck(QuicCertificateCheck.Required.Default)
            val store =
                when (val trust = platformChainTrust(storeChecks)) {
                    // Only where the platform's store checks after the handshake (Apple's SecTrust, Android's trust manager).
                    is PlatformChainTrust.InHandshake -> return@recordedBlocking
                    is PlatformChainTrust.AfterHandshake -> trust
                }
            // The platform decides how long its store takes (18 s for one chain on a CI simulator). The connect's time stands still, so
            // the store's verdict is what ends it; a check that outlasts its connect is ServerCheckOverdueVirtualTests'.
            val still = HandClock().clocks()
            mint().use { served ->
                withMintedCoreServer(realClock, served, onConnection = { it.close(QuicError.ApplicationError(APP_CODE)) }) { port ->
                    val refused =
                        try {
                            assertIs<TrustFailure.Chain>(
                                refusedBy { connectCore(realClock, port, loops = loops, options = storeChecks, clocks = still) },
                            )
                        } catch (failed: AssertionError) {
                            throw AssertionError("${failed.message}; ${storeAlone(store, served)}", failed)
                        }
                    assertEquals(refusalOf(store, served), refused.rejection, "the connect fails with what the store says of the chain")
                }
            }
        }

    /** What the platform's store says of [served]'s chain on its own. Each store has its words, and the order it looks at name and chain in. */
    private suspend fun refusalOf(
        store: PlatformChainTrust.AfterHandshake,
        served: PeerCertificate,
    ): PeerCertificateRejection =
        when (val said = store.judge.judge(SERVER_NAME, listOf(served.der()))) {
            is SystemTrustVerdict.Refused -> said.rejection
            is SystemTrustVerdict.Untrusted -> PeerCertificateRejection.UntrustedBySystem(SERVER_NAME, said.failure)
            is SystemTrustVerdict.Trusted -> fail("a store trusts a certificate that was minted a moment ago")
        }

    /** How long the platform's store takes over [served]'s chain on its own, outside any connect: a failure's evidence. */
    private suspend fun storeAlone(
        store: PlatformChainTrust.AfterHandshake,
        served: PeerCertificate,
    ): String {
        val started = TimeSource.Monotonic.markNow()
        return try {
            val verdict = withTimeout(STORE_ALONE_WITHIN) { store.judge.judge(SERVER_NAME, listOf(served.der())) }
            "the store alone answered the same chain $verdict in ${started.elapsedNow()}"
        } catch (_: TimeoutCancellationException) {
            "the store alone had not answered the same chain within $STORE_ALONE_WITHIN"
        }
    }

    private companion object {
        const val APP_CODE = 0x2AL

        /** The name [connectCore] has the server checked for. */
        const val SERVER_NAME = "localhost"
        val STORE_ALONE_WITHIN = 20.seconds
    }
}
