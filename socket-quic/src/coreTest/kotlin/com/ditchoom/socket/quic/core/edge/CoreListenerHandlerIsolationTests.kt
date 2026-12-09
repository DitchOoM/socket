package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A connection handler that throws ends its own connection only, as [com.ditchoom.socket.quic.QuicListener.serve]
 * says: the listener keeps serving, and the connections beside it go on.
 */
@OptIn(ExperimentalAtomicApi::class)
class CoreListenerHandlerIsolationTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("isolation")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(10.seconds),
        )

    @Test
    fun aHandlerThatThrowsEndsOnlyItsOwnConnection() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val listener = assertIs<QuicServe.Serving<*>>(serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), options)).value
                listener as com.ditchoom.socket.quic.QuicListener
                val handled = AtomicInt(0)
                // Outside the test's scope, so a failure of serve is read here rather than failing the test.
                val outside = CoroutineScope(SupervisorJob())
                val serving =
                    outside.async {
                        listener.serve {
                            val connection = this
                            if (handled.incrementAndFetch() == 1) throw IllegalStateException("the first handler fails")
                            connection.handleStreams { incoming ->
                                val (send, receive) = assertIs<QuicStream>(incoming)
                                receive.seam.readEach { send.seam.write(it) }
                                send.finish()
                            }
                        }
                    }
                try {
                    // The first connection's handler throws: its connection closes.
                    connect(listener.port).getOrElse { throw AssertionError("first connect: $it") }.awaitEnd()
                    // The listener still serves, and a second connection is answered.
                    val echoed =
                        withTimeout(BOUND) {
                            connectQuicOnCore(peer(listener.port), options, TransportConfig.Default, WAIT) { connection ->
                                connection
                                    .openStream { (send, receive) ->
                                        val out = BufferFactory.network().allocate(4)
                                        out.writeInt(0x0102_0304)
                                        out.resetForRead()
                                        assertEquals(StreamWrite.Written, send.seam.write(out, SendEnd.Finish))
                                        var got = 0
                                        receive.seam.readEach { got += it.remaining() }
                                        got
                                    }.getOrElse { throw AssertionError("no stream: $it") }
                            }
                        }
                    assertEquals(4, assertIs<QuicConnect.Connected<Int>>(echoed).value)
                    if (serving.isCompleted) fail("serve ended with ${serving.getCompletionExceptionOrNull()}")
                } finally {
                    outside.cancel()
                    listener.close()
                }
            }
        }

    private suspend fun connect(port: Int) = connectQuicOnCore(peer(port), options, TransportConfig.Default, WAIT)

    private fun peer(port: Int) = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds

        /** Well inside the idle timeout: a listener that stopped serving never answers the second connection. */
        val BOUND = 5.seconds
    }
}
