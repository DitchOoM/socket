package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * What the owner's ends tell and do, on virtual time and in forced order (no waiting on a clock, no repeats): a graceful close
 * that ran out of time reports the streams that were not acknowledged in the delivery words, and a stream block that is
 * cancelled resets its stream only once everything it wrote was acknowledged (owner answer 5).
 */
class OwnerCloseVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aGracefulCloseThatRanOutOfTimeReportsTheStreamNobodyAcknowledged() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val handling = launch { server.acceptEachStream { awaitCancellation() } }
            // The server's acknowledgements are held: what the client sends is never acknowledged.
            pair.hold(End.Server)
            var written = false
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes()))
                written = true
            }
            pair.runUntil { written }
            pair.runFor(pair.oneWay * 4)
            var report: ShutdownReport? = null
            launch { report = client.close(Shutdown.Graceful(within = 1.seconds)) }
            pair.runUntil { report != null }

            val unfinished = assertIs<QuicUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single())
            assertEquals(UnfinishedWhy.LimitReached, unfinished.why)
            val stream = unfinished.streams.single()
            assertEquals(PAYLOAD.toLong(), stream.sentNoAck.inWholeBytes, "went out, no ACK covers it")
            assertEquals(0L, stream.notSent.inWholeBytes)
            assertEquals(0L, stream.acked.inWholeBytes)
            handling.cancel()
        }

    @Test
    fun aCancelledStreamBlockResetsItsStreamOnlyOnceWhatItWroteIsAcknowledged() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val incoming = CompletableDeferred<QuicIncomingStream>()
            val handling =
                launch {
                    server.acceptEachStream {
                        incoming.complete(this)
                        awaitCancellation()
                    }
                }
            pair.hold(End.Server)
            var written = false
            val block =
                launch {
                    client.openStream {
                        assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes()))
                        written = true
                        awaitCancellation()
                    }
                }
            pair.runUntil { written && incoming.isCompleted }
            val receive = receiveOf(incoming.await())
            var end: ScopedRead.NoData? = null
            val reading =
                launch {
                    while (end == null) {
                        receive.seam.read { it.remaining() }.fold({ }, { end = it })
                    }
                }
            block.cancel()
            // Nothing the block wrote is acknowledged yet: the reset waits, however long that is.
            pair.runFor(10.seconds)
            assertNull(end, "the stream was reset before the peer acknowledged what the block wrote")
            pair.release(End.Server)
            pair.runUntil { end != null }
            assertIs<ScopedRead.End.PeerReset>(end)
            reading.cancel()
            handling.cancel()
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
