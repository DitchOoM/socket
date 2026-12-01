package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicHandshakeReached
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.ServerCertVerifier
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.serveQuicOnCore
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server check that outlasts what was left of the connect's timeout ends the connect as
 * [QuicConnectionEnd.HandshakeTimedOut], never as an end the core does not report. (A peer that never answers is
 * `CoreConnectTimeoutTests`.)
 */
class CoreConnectDeadlineTests {
    @Test
    fun aServerCheckThatOutlastsTheTimeoutEndsAsAHandshakePastItsDeadline() =
        coreTest("CoreConnectDeadlineTests.aServerCheckThatOutlastsTheTimeoutEndsAsAHandshakePastItsDeadline") {
            val served = serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), coreTestOptions)
            val listener = assertIs<QuicServe.Serving<QuicListener>>(served).value
            // The server holds each connection, so nothing but the client's own check can end it.
            val serving = launch { listener.handleConnections { it.awaitEnd() } }
            try {
                val silent = coreTestOptions.copy(serverCertVerifiers = listOf(ServerCertVerifier { awaitCancellation() }))
                val connect = withTimeout(HANG_GUARD) { connectQuicOnCore(peerAt(listener.port), silent, TransportConfig(), TIMEOUT) }
                val timedOut = assertIs<QuicConnectionEnd.HandshakeTimedOut>(assertIs<QuicConnect.Failed>(connect).end)
                assertEquals(QuicHandshakeReached.PeerAnswered, timedOut.progress.reached, "the handshake itself completed")
            } finally {
                serving.cancel()
                listener.close()
            }
        }

    private fun peerAt(port: Int) = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 2.seconds
        val HANG_GUARD = 20.seconds
    }
}
