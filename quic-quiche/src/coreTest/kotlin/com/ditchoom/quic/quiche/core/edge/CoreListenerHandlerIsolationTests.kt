package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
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
 * A connection handler that throws ends its own connection only, as [com.ditchoom.quic.QuicListener.serve]
 * says: the listener keeps serving, and the connections beside it go on.
 */
@OptIn(ExperimentalAtomicApi::class)
class CoreListenerHandlerIsolationTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("isolation")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    @Test
    fun aHandlerThatThrowsEndsOnlyItsOwnConnection() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val listener =
                    when (
                        val served =
                            serveQuicOnCore(
                                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                                platformTlsConfig(),
                                options.forServer(),
                                memory = leakedMemory(),
                            )
                    ) {
                        is QuicServe.Serving -> served.value
                        is QuicServe.NotServing -> throw AssertionError("not serving: $served")
                    }
                val handled = AtomicInt(0)
                // Outside the test's scope, so a failure of serve is read here rather than failing the test.
                val outside = CoroutineScope(SupervisorJob())
                val serving =
                    outside.async {
                        listener.serve {
                            val connection = this
                            if (handled.incrementAndFetch() == 1) throw IllegalStateException("the first handler fails")
                            connection.acceptEachStream {
                                val (send, receive) = assertIs<QuicStream>(this)
                                receive.seam.readEach { send.seam.write(it) }
                                send.closeWrite()
                            }
                        }
                    }
                try {
                    // The first connection's handler throws: its connection closes.
                    connect(listener.port.number).getOrElse { throw AssertionError("first connect: $it") }.awaitEnd()
                    // The listener still serves, and a second connection is answered.
                    val echoed =
                        withTimeout(BOUND) {
                            connectQuicOnCore(peer(listener.port.number), options, TransportConfig.Default.leaked(), WAIT) { connection ->
                                connection
                                    .openStream {
                                        val out = BufferFactory.deterministic().allocate(4.bytes)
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
                    listener.closeAll()
                }
            }
        }

    private suspend fun connect(port: Int) = connectQuicOnCore(peer(port), options, TransportConfig.Default.leaked(), WAIT)

    private fun peer(port: Int) = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost")

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds

        /** Well inside the idle timeout: a listener that stopped serving never answers the second connection. */
        val BOUND = 5.seconds
    }
}
