package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A write that ends our side carries the FIN with its last bytes, on a real core client and server over a 60 ms round
 * trip, on virtual time: a request that fits a datagram leaves as one datagram, raw or a value, and a write larger than
 * quiche takes at once ends the stream only with its last byte.
 */
class FinWithDataVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aRequestThatFitsADatagramLeavesAsOneDatagramCarryingItsFin() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val (send, _) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream was opened: $it") }
            val got = Received(pair)
            launch { got.readAll(serverSide.acceptStream()) }
            val from = pair.now()
            var wrote: StreamWrite? = null
            launch { wrote = send.seam.write(bytes(REQUEST), SendEnd.Finish, Deadline.Within(1.hours)) }
            pair.runUntil { got.endedAt >= 0 }

            assertEquals(StreamWrite.Written, wrote)
            assertEquals(REQUEST.toLong(), got.bytes, "the server read the whole request, then its end")
            val request = pair.sentBy(End.Client, from).filter { it.at < got.endedAt }
            assertEquals(1, request.size, "the request and its FIN left in one datagram: ${request.map { it.bytes.size }}")
        }

    @Test
    fun aValueSentWithTheFinishLeavesAsOneDatagramCarryingItsFin() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val got = Received(pair)
            launch { got.readAll(serverSide.acceptStream()) }
            val from = pair.now()
            var sent = false
            launch {
                val (send, _) =
                    pair.client.connection
                        .public()
                        .open()
                        .getOrElse { error("no stream was opened: $it") }
                send.seam.writeValue(NOTE, NoteCodec, SendEnd.Finish)
                sent = true
            }
            pair.runUntil { got.endedAt >= 0 && sent }

            assertEquals((NoteCodec.HEADER + 4 + NOTE.text.length).toLong(), got.bytes)
            val request = pair.sentBy(End.Client, from).filter { it.at < got.endedAt }
            assertEquals(1, request.size, "the frame and its FIN left in one datagram: ${request.map { it.bytes.size }}")
        }

    /**
     * quiche takes what its flow window allows of a write larger than the window, and our FIN goes with the piece that takes the
     * last byte and with no other: the peer reads every byte before the end.
     */
    @Test
    fun aWriteLargerThanQuicheTakesAtOnceEndsTheStreamOnlyWithItsLastByte() =
        VirtualPair.with(options) { pair ->
            val sends = ArrayList<StreamSend>()
            // The server offered the pair's first client: taken, so the next offer is the recording client's.
            pair.accept()
            val client = pair.reconnect(options) { RecordingStreamSends(it, sends) }
            var established = false
            launch {
                client.connection.established()
                established = true
            }
            var serverSide: CoreConnection? = null
            launch { serverSide = pair.accept() }
            pair.runUntil { established && serverSide != null }
            val (send, _) =
                client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream was opened: $it") }
            var wrote: StreamWrite? = null
            launch { wrote = send.seam.write(bytes(LARGE), SendEnd.Finish, Deadline.Within(1.hours)) }
            pair.runFor(1.seconds)
            assertEquals(null, wrote, "nobody reads yet: the write waits with bytes quiche has not taken")

            val got = Received(pair)
            launch { got.readAll(checkNotNull(serverSide).acceptStream()) }
            pair.runUntil { got.endedAt >= 0 && wrote != null }

            assertEquals(StreamWrite.Written, wrote)
            assertEquals(LARGE.toLong(), got.bytes, "every byte arrived before the end")
            val pieces = sends.filter { it.offered > 0 }
            assertTrue(pieces.size > 1, "quiche took the write in pieces: $pieces")
            val ending = pieces.filter { it.fin && it.took == it.offered }
            assertEquals(1, ending.size, "one piece ended the stream: $pieces")
            assertEquals(pieces.last { it.took > 0 }, ending.single(), "and it is the last one quiche took: $pieces")
            assertEquals(LARGE, pieces.sumOf { maxOf(it.took, 0) }, "the pieces quiche took add up to the write: $pieces")
        }

    /** One stream send the client's core asked of quiche: what it offered, whether with the FIN, and what quiche took. */
    private data class StreamSend(
        val offered: Int,
        val fin: Boolean,
        val took: Int,
    )

    private class RecordingStreamSends(
        private val inner: QuicheApi,
        private val sends: MutableList<StreamSend>,
    ) : QuicheApi by inner {
        override fun connStreamSendStep(
            conn: QuicheConn,
            streamId: QuicStreamId,
            buf: Long,
            bufLen: Int,
            fin: Boolean,
        ): StreamSendStep =
            inner.connStreamSendStep(conn, streamId, buf, bufLen, fin).also { step ->
                sends += StreamSend(bufLen, fin, step.fold(took = { it }, full = { 0 }, refused = { code, _ -> code }))
            }
    }

    /** What the server read of one stream, and when, on the pair's clock, its end arrived. */
    private class Received(
        private val pair: VirtualPair,
    ) {
        var bytes = 0L
        var endedAt = -1L

        suspend fun readAll(stream: QuicByteStream) {
            while (stream.read(1.hours) { bytes += it.remaining() } is ScopedReadResult.Data<*>) Unit
            endedAt = pair.now()
        }
    }

    private fun bytes(size: Int) =
        BufferFactory.deterministic().allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val REQUEST = 512
        val NOTE = Note(1, "n".repeat(REQUEST))

        /** Larger than a stream's initial flow window. */
        const val LARGE = 4 * 1024 * 1024
    }
}
