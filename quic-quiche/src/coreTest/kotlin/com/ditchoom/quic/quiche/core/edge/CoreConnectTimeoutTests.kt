package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A connect's timeout bounds each candidate's handshake, and a handshake it cuts short is answered as a value, the
 * connection ended as a handshake timeout, never raised: the connect's timeout and the handshake policy's bound are one
 * deadline, the nearer of the two, which the connection owns.
 */
class CoreConnectTimeoutTests {
    @Test
    fun aHandshakeTheConnectsTimeoutCutsShortIsAnsweredAsAHandshakeTimeout() =
        recordedBlocking {
            silentPeer { port ->
                var ran = false
                // Only the connect's timeout can end this handshake: the policy and the idle timer are out of reach of the guard.
                val connect =
                    withTimeout(HANG_GUARD) {
                        connectQuicOnCore(peerOn(port), onlyTheConnectBounds, TransportConfig.Default.leaked(), TIMEOUT) {
                            ran =
                                true
                        }
                    }
                val failed = assertIs<QuicConnect.Failed>(connect, "a connect its timeout cut short answered $connect")
                assertIs<QuicConnectionEnd.TimedOut.Handshake>(failed.end, "ended ${failed.end}")
                assertFalse(ran, "the block ran for a handshake that never completed")
            }
        }

    @Test
    fun aConnectThatMayWaitLongerEndsAtTheHandshakePolicysBound() =
        recordedBlocking {
            silentPeer { port ->
                // The connect itself may wait far past the guard, as may the idle timer: only the policy's bound can end it in time.
                val bounded = onlyTheConnectBounds.withHandshakePolicy(HandshakePolicy.Bounded(TIMEOUT))
                val connect = withTimeout(HANG_GUARD) { connectQuicOnCore(peerOn(port), bounded, TransportConfig.Default.leaked(), FAR) }
                assertIs<QuicConnectionEnd.TimedOut.Handshake>(assertIs<QuicConnect.Failed>(connect, "$connect").end)
            }
        }

    @Test
    fun aTimeoutBeyondTheClocksRangeNeverEndsAHandshake() =
        recordedBlocking {
            silentPeer { port ->
                val unbounded =
                    options
                        .withHandshakePolicy(
                            HandshakePolicy.UntilClosed,
                        ).withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
                for (beyond in listOf(Int.MAX_VALUE.days, Long.MAX_VALUE.nanoseconds)) {
                    // Only the caller's own bound ends this connect: the handshake's never falls due.
                    val connect =
                        withTimeoutOrNull(TIMEOUT) { connectQuicOnCore(peerOn(port), unbounded, TransportConfig.Default.leaked(), beyond) }
                    assertEquals(null, connect, "a timeout of $beyond ended the handshake at once")
                }
            }
        }

    @Test
    fun aReadBoundBeyondTheClocksRangeWaitsForTheBytes() =
        recordedBlocking {
            serveQuicOnCore(
                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                platformTlsConfig(),
                options.forServer(),
                memory = leakedMemory(),
            ) { listener ->
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            server.acceptEachStream {
                                when (this) {
                                    is QuicStream -> receive.seam.readEach { send.seam.write(it) }
                                    is QuicReceiveStream -> seam.readEach { }
                                }
                            }
                        }
                    }
                val echoed =
                    connectQuicOnCore(peerOn(listener.port.number), options, TransportConfig.Default.leaked(), TIMEOUT * 10) { client ->
                        client
                            .openStream {
                                val out = client.bufferFactory.allocate(1.bytes)
                                out.writeByte(7)
                                out.resetForRead()
                                send.seam.write(out)
                                out.freeNativeMemory()
                                receive
                                    .seam
                                    .read(
                                        Deadline.Within(Int.MAX_VALUE.days),
                                    ) { it.readByte() }
                                    .fold({ "byte $it" }, { "no byte: $it" })
                            }.getOrElse { "no stream: $it" }
                    }
                assertEquals("byte 7", assertIs<QuicConnect.Connected<String>>(echoed, "$echoed").value)
                serving.cancel()
            }
            Unit
        }

    private suspend fun silentPeer(block: suspend (Int) -> Unit) {
        val silent = UdpSocket.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral))
        try {
            block(silent.localAddress.port.number)
        } finally {
            silent.close()
        }
    }

    private fun peerOn(port: Int) = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 700.milliseconds
        val IDLE = 10.seconds
        val FAR = 10.minutes
        val HANG_GUARD = 60.seconds
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(IDLE) as IdleTimeout.After.Made.Ok).timeout)

        /** Nothing but the connect's own timeout (or a bound a test adds) ends a handshake: no policy bound, an idle timer far off. */
        val onlyTheConnectBounds =
            options
                .withHandshakePolicy(
                    HandshakePolicy.UntilClosed,
                ).withIdleTimeout((IdleTimeout.After.of(FAR) as IdleTimeout.After.Made.Ok).timeout)
    }
}
