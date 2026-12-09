package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.HostResolver
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.NameResolution
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicHandshakeReached
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.quic.trust.ServerCertVerifier
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
 * [QuicConnectionEnd.Lifecycle.NeverSent], and a server check that outlasts what was left of it as
 * [QuicConnectionEnd.TimedOut.Handshake] — never as an exception, and never as an end the core does not report. (A peer that never answers is `CoreConnectTimeoutTests`.)
 */
class CoreConnectDeadlineTests {
    @Test
    fun aServerCheckThatOutlastsTheTimeoutEndsAsAHandshakePastItsDeadline() =
        recordedBlocking {
            val served = serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), coreTestOptions)
            val listener = assertIs<QuicServe.Serving<QuicListener>>(served).value
            // The server holds each connection, so nothing but the client's own check can end it.
            val serving = launch { listener.handleConnections { it.awaitEnd() } }
            try {
                val silent = coreTestOptions.copy(serverCertVerifiers = listOf(ServerCertVerifier { awaitCancellation() }))
                val connect = withTimeout(HANG_GUARD) { connectQuicOnCore(peerAt(listener.port), silent, TransportConfig.Default, TIMEOUT) }
                val timedOut = assertIs<QuicConnectionEnd.TimedOut.Handshake>(assertIs<QuicConnect.Failed>(connect).end)
                assertEquals(QuicHandshakeReached.PeerAnswered, timedOut.progress.reached, "the handshake itself completed")
            } finally {
                serving.cancel()
                listener.close()
            }
        }

    @Test
    fun aNameThatNeverResolvesEndsTheConnectAtItsTimeout() =
        recordedBlocking {
            // A resolver that never answers: the connect's timeout bounds the whole connect, its name resolution included.
            val silent = TransportConfig.Default.withNameResolution(NameResolution.Via(HostResolver { awaitCancellation() }))
            val started = TimeSource.Monotonic.markNow()
            val connect =
                withTimeout(HANG_GUARD) { connectQuicOnCore(QuicPeer.Named("never.invalid", 443), coreTestOptions, silent, TIMEOUT) }
            val took = started.elapsedNow()
            val neverSent = assertIs<QuicConnectionEnd.Lifecycle.NeverSent>(assertIs<QuicConnect.Failed>(connect).end)
            assertEquals(QuicPreSendHold.ResolvingName, neverSent.held, "the name never resolved")
            assertTrue(took < TIMEOUT + SLACK, "the connect ended within its $TIMEOUT: it took $took")
        }

    private fun peerAt(port: Int) = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 2.seconds
        val HANG_GUARD = 20.seconds

        /** Scheduling slack past the timeout for the answer to come back. */
        val SLACK = 2.seconds
    }
}
