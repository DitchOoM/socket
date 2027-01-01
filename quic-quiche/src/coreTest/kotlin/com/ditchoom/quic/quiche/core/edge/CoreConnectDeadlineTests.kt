@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicHandshakeReached
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The connect's timeout bounds the whole connect: a name that never resolves ends the connect as
 * [QuicConnectionEnd.TimedOut.NeverSent], and a server check that outlasts what was left of it as
 * [QuicConnectionEnd.TimedOut.Handshake] — never as an exception, and never as an end the core does not report. (A peer that never answers is `CoreConnectTimeoutTests`.)
 */
class CoreConnectDeadlineTests {
    @Test
    fun aServerCheckThatOutlastsTheTimeoutEndsAsAHandshakePastItsDeadline() =
        recordedBlocking {
            val served =
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    coreTestOptions.forServer(),
                    memory = leakedMemory(),
                )
            val listener = assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(served).value
            // The server holds each connection, so nothing but the client's own check can end it.
            val serving = launch { listener.serve { awaitEnd() } }
            try {
                val silent =
                    coreTestOptions.withCertificateCheck(
                        CertificateCheck.VerifiersOnly.of(ServerCertVerifier { awaitCancellation() }),
                    )
                val connect =
                    withTimeout(
                        HANG_GUARD,
                    ) { connectQuicOnCore(peerAt(listener.port.number), silent, TransportConfig.Default.leaked(), TIMEOUT) }
                val timedOut = assertIs<QuicConnectionEnd.TimedOut.Handshake>(assertIs<QuicConnect.Failed>(connect).end)
                assertEquals(QuicHandshakeReached.PeerAnswered, timedOut.progress.reached, "the handshake itself completed")
            } finally {
                serving.cancel()
                listener.closeAll()
            }
        }

    @Test
    fun aNameThatNeverResolvesEndsTheConnectAtItsTimeout() =
        recordedBlocking {
            // A resolver that never answers: the connect's timeout bounds the whole connect, its name resolution included.
            val silent = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via(HostResolver { awaitCancellation() }))
            val started = TimeSource.Monotonic.markNow()
            val connect =
                withTimeout(HANG_GUARD) { connectQuicOnCore(Dial("never.invalid", 443), coreTestOptions, silent, TIMEOUT) }
            val took = started.elapsedNow()
            // The same failure as a TCP connect's to that name.
            val expected = TransportFailure.UnknownHost.ResolveFailed(Host("never.invalid") as Host.Name, ResolveFailure.TimedOut)
            assertEquals(expected, assertIs<QuicConnect.NameNotResolved>(connect).why)
            assertTrue(took < TIMEOUT + SLACK, "the connect ended within its $TIMEOUT: it took $took")
        }

    private fun peerAt(port: Int) = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 2.seconds
        val HANG_GUARD = 20.seconds

        /** Scheduling slack past the timeout for the answer to come back. */
        val SLACK = 2.seconds
    }
}
