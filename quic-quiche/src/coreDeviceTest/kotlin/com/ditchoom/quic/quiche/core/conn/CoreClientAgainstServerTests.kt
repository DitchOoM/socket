package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.coreConnect
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The core's connection, client side, against today's server over a real socket: the handshake, a 1 MiB stream
 * written as fast as flow control allows, the same bytes echoed back, the connection closed and seen closed.
 */
class CoreClientAgainstServerTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /**
     * The server keeps each connection open after its handler returns until the client closes it. With the default
     * linger it closed once its echo was acknowledged, racing the client's close: a host slow to call close() (the
     * Windows JFR-ring lane) saw the server's close first, and ByPeer was the right answer to a test asking ByLocal.
     */
    private val serverOptions =
        options.withCloseLinger(
            (QuicCloseLinger.UntilPeerDone.of(10.seconds) as QuicCloseLinger.UntilPeerDone.Made.Ok).linger,
        )

    @Test
    fun aCoreClientEchoesOneMebibyteByteExactAndClosesItsConnection() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreClientAgainstServerTests::class) {
                withCoreStreamServer(
                    realClock,
                    options = serverOptions.forServer(),
                    onStream = { stream ->
                        while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
                        stream.finishWriting()
                    },
                ) { server ->
                    val payload = Random(7).nextBytes(PAYLOAD)
                    val echoed = withContext(Dispatchers.IO) { echoThroughCoreClient(server.port, payload) }
                    val got = echoed.second
                    val firstDiff = (0 until minOf(got.size, payload.size)).firstOrNull { got[it] != payload[it] } ?: -1
                    val nextMatch =
                        if (firstDiff <
                            0
                        ) {
                            -1
                        } else {
                            (firstDiff until payload.size).firstOrNull {
                                payload.copyOfRange(it, minOf(it + 32, payload.size)).contentEquals(
                                    got.copyOfRange(
                                        firstDiff,
                                        minOf(
                                            firstDiff + 32,
                                            got.size,
                                        ),
                                    ),
                                )
                            }
                                ?: -2
                        }
                    assertContentEquals(
                        payload,
                        got,
                        "${echoed.first}; first difference at $firstDiff; echo resumes at payload offset $nextMatch",
                    )
                }
            }
        }

    /** Connects a core client, writes [payload] on one stream and finishes it, reads the echo to its end, closes. */
    private suspend fun echoThroughCoreClient(
        port: Int,
        payload: ByteArray,
    ): Pair<String, ByteArray> {
        val client =
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = Host("127.0.0.1"),
                port = port,
                identity = Host("localhost"),
                options = options,
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                readPolicy = Deadline.Within(10.seconds),
                writePolicy = Deadline.Within(10.seconds),
                loops = realClock.loops,
            )
        val received = ByteArrayOutputStream()
        val stream = client.connection.openStream()
        var endedBy = "not ended"
        coroutineScope {
            val reader =
                async {
                    while (true) {
                        if (stream.read(10.seconds) { received.write(it.readByteArray(it.remaining())) } !is ScopedReadResult.Data<*>) {
                            endedBy = "fin after ${payload.size} written"
                            break
                        }
                    }
                }
            stream.writeFully(
                BufferFactory.Default.allocate(payload.size.bytes).apply {
                    writeBytes(payload)
                    resetForRead()
                },
                10.seconds,
            )
            (stream as OwnedHalfCloseable).finishWriting()
            reader.await()
        }
        // A client slow to close, as on a loaded host: the server must still leave the close to it.
        delay(SLOW_CLOSE)
        client.connection.close(QuicError.NoError)
        // quiche reports the connection closed once its draining period after our close has run out.
        assertIs<ConnEnd.ByLocal>((client.connection.end() as EdgeEnd.Ended).end, "the connection ended by our close")
        return endedBy to received.toByteArray()
    }

    private companion object {
        const val PAYLOAD = 1 shl 20
        val SLOW_CLOSE = 1.seconds
    }
}
