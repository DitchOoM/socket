package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * What a client wrote and finished before a graceful close reaches the server's reader as data and then the FIN,
 * however late that reader reads: the close ends the connection, not what it delivered (RFC 9000 section 10.2).
 */
class FinBeforeCloseVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** The server's reader takes the first chunk, then reads again only once the client's close ended the connection. */
    @Test
    fun aReaderThatReadsAfterThePeersGracefulCloseGetsTheDataThenTheFin() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val release = CompletableDeferred<Unit>()
            // The handler holds its stream open while the test reads it: a handler that returns completes its stream.
            launch {
                server.acceptEachStream {
                    incoming.complete(this)
                    release.await()
                }
            }
            lateinit var stream: QuicStream
            var opened = false
            launch {
                stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes()))
                opened = true
            }
            pair.runUntil { opened && incoming.isCompleted }
            val receive = receiveOf(incoming.await())
            var first = 0
            launch { receive.seam.read { first = it.remaining() } }
            pair.runUntil { first > 0 }

            var closed = false
            launch {
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(), SendEnd.Finish))
                client.close(Shutdown.Graceful())
                closed = true
            }
            pair.runUntil { closed }
            pair.runUntil { server.life() !is QuicConnectionLife.Open }

            val after = ArrayList<String>()
            var done = false
            launch {
                while (!done) {
                    receive.seam.read { it.remaining() }.fold({ after += "data $it" }, {
                        after += it.toString()
                        done = true
                    })
                }
            }
            pair.runUntil { done }
            release.complete(Unit)
            assertEquals(listOf("data $PAYLOAD", ScopedRead.End.PeerFinished.toString()), after)
        }

    /**
     * The server's read takes the stream's last bytes with its FIN, and the next read comes only after the client's
     * close ended the connection: it reads the FIN, not the close (Android API 28 CI: `ConnectionEnded` instead of
     * `PeerFinished`, as the stream's receiving side had ended while the stream itself was still live).
     */
    @Test
    fun aReadAfterTheCloseOfAStreamWhoseFinWasTakenWithItsLastBytesReadsTheFin() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val release = CompletableDeferred<Unit>()
            launch {
                server.acceptEachStream {
                    incoming.complete(this)
                    release.await()
                }
            }
            var finished = false
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(), SendEnd.Finish))
                finished = true
            }
            pair.runUntil { finished && incoming.isCompleted }
            pair.runFor(pair.oneWay * 4)
            val receive = receiveOf(incoming.await())
            var first = 0
            launch { receive.seam.read { first = it.remaining() } }
            pair.runUntil { first > 0 }
            assertEquals(PAYLOAD, first, "the one read took every byte, with the FIN behind them")

            var closed = false
            launch {
                client.close(Shutdown.Graceful())
                closed = true
            }
            pair.runUntil { closed && server.life() !is QuicConnectionLife.Open }

            var after = ""
            launch { after = receive.seam.read { it.remaining() }.fold({ "data $it" }, { it.toString() }) }
            pair.runUntil { after.isNotEmpty() }
            release.complete(Unit)
            assertEquals(ScopedRead.End.PeerFinished.toString(), after)
        }

    private fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
        when (incoming) {
            is QuicStream -> incoming.receive
            is QuicReceiveStream -> incoming
        }

    private fun bytes() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 600
    }
}
