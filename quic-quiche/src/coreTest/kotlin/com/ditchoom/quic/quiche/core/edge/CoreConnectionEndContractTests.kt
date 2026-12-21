package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What code running on a connection is told when the connection ends, through the public entry points on every
 * platform. Nothing is cancelled: a block waiting on the connection ([QuicConnection.awaitEnd], or a handler of its
 * streams) returns with the end, whether the peer closed or the connection idled out, and a block that closed its own
 * connection runs on to its own return. A reply the block never read does not hold it past the peer's close.
 */
class CoreConnectionEndContractTests {
    @Test
    fun aServerHandlerWaitingOnItsStreamsReturnsWithTheClientsClose() =
        recordedBlocking {
            val offered = CompletableDeferred<Unit>()
            val handled = CompletableDeferred<QuicConnectionEnd>()
            serving(options) { listener ->
                val serving =
                    launch {
                        listener.serve {
                            val it = this
                            offered.complete(Unit)
                            handled.complete(it.handleStreams { })
                        }
                    }
                val client = connected(connect(listener.port.number, options))
                // A close that reached the server with the client's last handshake flight would end the connection in the
                // serve that completes its handshake, which is never offered: the client closes once its handler runs.
                withTimeout(CLOSE_BOUND) { offered.await() }
                client.abort(QuicError.ApplicationError(CLIENT_CODE))
                assertEquals<QuicConnectionEnd>(
                    QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(CLIENT_CODE)),
                    withTimeout(CLOSE_BOUND) { handled.await() },
                )
                serving.cancel()
            }
        }

    @Test
    fun aClientBlockWaitingOnTheConnectionReturnsWithTheServersClose() =
        recordedBlocking {
            serving(options) { listener ->
                // The handler returns at once: the server closes the connection gracefully.
                val serving = launch { listener.serve { } }
                val connect = connectBlock(listener.port.number, options) { it.awaitEnd() }
                val end = assertIs<QuicConnect.Connected<QuicConnectionEnd>>(connect, "$connect").value
                assertEquals<QuicConnectionEnd>(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError), end)
                serving.cancel()
            }
        }

    @Test
    fun aBlockThatClosesItsOwnConnectionRunsToItsOwnReturn() =
        recordedBlocking {
            serving(options) { listener ->
                val serving = launch { listener.serve { awaitEnd() } }
                val connect =
                    connectBlock(listener.port.number, options) { connection ->
                        connection.abort(QuicError.ApplicationError(CLIENT_CODE))
                        // Time for anything that saw the end to stop this block, were anything to.
                        delay(GRACE)
                        connection.life()
                    }
                val life = assertIs<QuicConnect.Connected<QuicConnectionLife>>(connect, "$connect").value
                assertEquals<QuicConnectionEnd>(
                    QuicConnectionEnd.ByASide.ByLocal(QuicError.ApplicationError(CLIENT_CODE)),
                    assertIs<QuicConnectionLife.Ended>(life).end,
                )
                serving.cancel()
            }
        }

    @Test
    fun bothEndsReturnWithTheIdleTimeout() =
        recordedBlocking {
            val idle = options.withIdleTimeout((IdleTimeout.After.of(1.seconds) as IdleTimeout.After.Made.Ok).timeout)
            val handled = CompletableDeferred<QuicConnectionEnd>()
            serving(idle) { listener ->
                val serving =
                    launch {
                        listener.serve {
                            val it = this
                            handled.complete(it.handleStreams { })
                        }
                    }
                val connect = connectBlock(listener.port.number, idle) { withTimeout(IDLE_BOUND) { it.awaitEnd() } }
                assertIs<QuicConnectionEnd.TimedOut.Idle>(assertIs<QuicConnect.Connected<QuicConnectionEnd>>(connect).value)
                assertIs<QuicConnectionEnd.TimedOut.Idle>(withTimeout(IDLE_BOUND) { handled.await() })
                serving.cancel()
            }
        }

    @Test
    fun aBlockThatNeverReadsTheReplyReturnsWithTheServersClose() =
        recordedBlocking {
            // The client's idle timeout is far past the bound: only the server's close can end the wait in time.
            val patient = options.withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
            serving(options) { listener ->
                val serving =
                    launch {
                        listener.serve {
                            val connection = this
                            val replied = CompletableDeferred<Unit>()
                            launch {
                                connection.handleStreams {
                                    val stream = this as QuicStream
                                    stream.receive.seam.readEach { }
                                    stream.send.seam.writeAndFree(text(REPLY), SendEnd.Finish)
                                    replied.complete(Unit)
                                }
                            }
                            replied.await()
                            connection.close(Shutdown.Graceful())
                        }
                    }
                val connect =
                    connectBlock(listener.port.number, patient) { connection ->
                        val stream = connection.open().getOrElse { throw AssertionError("no stream: $it") }
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(text(REQUEST), SendEnd.Finish))
                        withTimeout(CLOSE_BOUND) { connection.awaitEnd() }
                    }
                assertEquals<QuicConnectionEnd>(
                    QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError),
                    assertIs<QuicConnect.Connected<QuicConnectionEnd>>(connect, "$connect").value,
                )
                serving.cancel()
            }
        }

    private suspend fun serving(
        options: QuicOptions,
        block: suspend (QuicListener) -> Unit,
    ) {
        assertIs<QuicServe.Serving<Unit>>(
            serveQuicOnCore(
                BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                platformTlsConfig(),
                options,
                block = block,
                memory = leakedMemory(),
            ),
        )
    }

    private fun peer(port: Int) = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost")

    private suspend fun connect(
        port: Int,
        options: QuicOptions,
    ): QuicConnect<QuicConnection> = connectQuicOnCore(peer(port), options, TransportConfig.Default.leaked(), WAIT)

    private suspend fun <R> connectBlock(
        port: Int,
        options: QuicOptions,
        block: suspend (QuicConnection) -> R,
    ): QuicConnect<R> = connectQuicOnCore(peer(port), options, TransportConfig.Default.leaked(), WAIT, block)

    private fun connected(connect: QuicConnect<QuicConnection>): QuicConnection =
        assertIs<QuicConnect.Connected<QuicConnection>>(connect, "$connect").value

    private fun text(content: String): ReadBuffer =
        BufferPool.io.allocate(content.length.bytes).apply {
            writeText(content)
            resetForRead()
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CLIENT_CODE = 0x7L
        const val REQUEST = "reply-then-close;"
        val REPLY = REQUEST.repeat(64)
        val WAIT = 10.seconds

        /** How long a peer's CONNECTION_CLOSE may take to reach code on loopback: far below any idle timeout here. */
        val CLOSE_BOUND: Duration = 5.seconds

        /** The idle timer fires at the timeout, give or take a PTO: an end still not told well past it never was. */
        val IDLE_BOUND: Duration = 10.seconds
        val GRACE = 250.milliseconds
        val options =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withPeerVerification(PeerVerification.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
