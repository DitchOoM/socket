package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import com.ditchoom.quic.handleStreams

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
                val started = TimeSource.Monotonic.markNow()
                var ran = false
                val connect = connectQuicOnCore(peerOn(port), options, TransportConfig.Default, TIMEOUT) { ran = true }
                val took = started.elapsedNow()
                val failed = assertIs<QuicConnect.Failed>(connect, "a connect its timeout cut short answered $connect")
                assertIs<QuicConnectionEnd.TimedOut.Handshake>(failed.end, "ended ${failed.end}")
                assertFalse(ran, "the block ran for a handshake that never completed")
                assertTrue(took < IDLE, "the connect's timeout of $TIMEOUT held it $took")
            }
        }

    @Test
    fun aConnectThatMayWaitLongerEndsAtTheHandshakePolicysBound() =
        recordedBlocking {
            silentPeer { port ->
                val started = TimeSource.Monotonic.markNow()
                val bounded = options.copy(handshakePolicy = HandshakePolicy.Bounded(TIMEOUT))
                val connect = connectQuicOnCore(peerOn(port), bounded, TransportConfig.Default, IDLE)
                val took = started.elapsedNow()
                assertIs<QuicConnectionEnd.TimedOut.Handshake>(assertIs<QuicConnect.Failed>(connect, "$connect").end)
                assertTrue(took < IDLE, "the policy's bound of $TIMEOUT held the connect $took")
            }
        }

    @Test
    fun aTimeoutBeyondTheClocksRangeNeverEndsAHandshake() =
        recordedBlocking {
            silentPeer { port ->
                val unbounded = options.copy(handshakePolicy = HandshakePolicy.UntilClosed, idleTimeout = IdleTimeout.After(60.seconds))
                for (beyond in listOf(Int.MAX_VALUE.days, Long.MAX_VALUE.nanoseconds)) {
                    // Only the caller's own bound ends this connect: the handshake's never falls due.
                    val connect = withTimeoutOrNull(TIMEOUT) { connectQuicOnCore(peerOn(port), unbounded, TransportConfig.Default, beyond) }
                    assertEquals(null, connect, "a timeout of $beyond ended the handshake at once")
                }
            }
        }

    @Test
    fun aReadBoundBeyondTheClocksRangeWaitsForTheBytes() =
        recordedBlocking {
            serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), options) { listener ->
                val serving =
                    launch {
                        listener.serve {
                            val server = this
                            server.handleStreams {
                                when (this) {
                                    is QuicStream -> receive.seam.readEach { send.seam.write(it) }
                                    is QuicReceiveStream -> seam.readEach { }
                                }
                            }
                        }
                    }
                val echoed =
                    connectQuicOnCore(peerOn(listener.port), options, TransportConfig.Default, TIMEOUT * 10) { client ->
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
        val silent = UdpSocket.bind(LOOPBACK, 0)
        try {
            block(silent.localAddress.port)
        } finally {
            silent.close()
        }
    }

    private fun peerOn(port: Int) = QuicPeer.Candidates(listOf(QuicCandidate(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 700.milliseconds
        val IDLE = 10.seconds
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(IDLE),
            )
    }
}
