package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.HandshakePolicy
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A connect's timeout bounds each candidate's handshake, and a handshake it cuts short is answered as a value, the
 * connection ended as a handshake timeout, never raised: the connect's timeout and the handshake policy's bound are one
 * deadline, the nearer of the two, which the connection owns.
 */
class CoreConnectTimeoutTests {
    @Test
    fun aHandshakeTheConnectsTimeoutCutsShortIsAnsweredAsAHandshakeTimeout() =
        coreTest("CoreConnectTimeoutTests.aHandshakeTheConnectsTimeoutCutsShortIsAnsweredAsAHandshakeTimeout") {
            silentPeer { port ->
                val started = TimeSource.Monotonic.markNow()
                var ran = false
                val connect = connectQuicOnCore(peerOn(port), options, TransportConfig(), TIMEOUT) { ran = true }
                val took = started.elapsedNow()
                val failed = assertIs<QuicConnect.Failed>(connect, "a connect its timeout cut short answered $connect")
                assertIs<QuicConnectionEnd.HandshakeTimedOut>(failed.end, "ended ${failed.end}")
                assertFalse(ran, "the block ran for a handshake that never completed")
                assertTrue(took < options.idleTimeout, "the connect's timeout of $TIMEOUT held it $took")
            }
        }

    @Test
    fun aConnectThatMayWaitLongerEndsAtTheHandshakePolicysBound() =
        coreTest("CoreConnectTimeoutTests.aConnectThatMayWaitLongerEndsAtTheHandshakePolicysBound") {
            silentPeer { port ->
                val started = TimeSource.Monotonic.markNow()
                val bounded = options.copy(handshakePolicy = HandshakePolicy.Bounded(TIMEOUT))
                val connect = connectQuicOnCore(peerOn(port), bounded, TransportConfig(), options.idleTimeout)
                val took = started.elapsedNow()
                assertIs<QuicConnectionEnd.HandshakeTimedOut>(assertIs<QuicConnect.Failed>(connect, "$connect").end)
                assertTrue(took < options.idleTimeout, "the policy's bound of $TIMEOUT held the connect $took")
            }
        }

    private suspend fun silentPeer(block: suspend (Int) -> Unit) {
        val silent = UdpSocket.bind(LOOPBACK, 0)
        try {
            block(silent.localAddress.port)
        } finally {
            silent.close()
        }
    }

    private fun peerOn(port: Int) = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 700.milliseconds
        val options = QuicOptions(alpnProtocols = listOf("test"), verifyPeer = false, idleTimeout = 10.seconds)
    }
}
