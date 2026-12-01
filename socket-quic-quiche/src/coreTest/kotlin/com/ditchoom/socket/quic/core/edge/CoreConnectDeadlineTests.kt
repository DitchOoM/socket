@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.flow.ExperimentalDatagramApi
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
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connect's timeout is its handshake's deadline, and every way past it is the connect's answer: a peer that never
 * answers, and a server whose check outlasts what was left of it, both end as [QuicConnectionEnd.HandshakeTimedOut] —
 * neither as the caller's cancellation nor as an end the core does not report.
 */
class CoreConnectDeadlineTests {
    @Test
    fun aPeerThatNeverAnswersEndsTheConnectAtItsTimeoutAsAHandshakePastItsDeadline() =
        coreTest("CoreConnectDeadlineTests.aPeerThatNeverAnswersEndsTheConnectAtItsTimeoutAsAHandshakePastItsDeadline") {
            // Bound and never read: the Initials land where nobody drains them, and nothing comes back.
            val silent = UdpSocket.bind(LOOPBACK, 0)
            try {
                // The connect's timeout is shorter than the handshake policy's own bound (10 s by default).
                val connect =
                    withTimeout(
                        HANG_GUARD,
                    ) { connectQuicOnCore(peerAt(silent.localAddress.port), coreTestOptions, TransportConfig(), TIMEOUT) }
                val timedOut = assertIs<QuicConnectionEnd.HandshakeTimedOut>(assertIs<QuicConnect.Failed>(connect).end)
                assertEquals(QuicHandshakeReached.NothingReceived, timedOut.progress.reached)
                assertTrue(
                    timedOut.progress.waited < POLICY_BOUND,
                    "ended at the connect's $TIMEOUT, not the policy's $POLICY_BOUND: ${timedOut.progress.waited}",
                )
            } finally {
                silent.close()
            }
        }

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

        /** The handshake policy's own default bound, well past [TIMEOUT]. */
        val POLICY_BOUND = 10.seconds
        val HANG_GUARD = 20.seconds
    }
}
