package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.HandwrittenHttp3FrameCodec
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3Request
import com.ditchoom.socket.http3.codec.Http3Setting
import com.ditchoom.socket.http3.codec.Http3SettingId
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.QpackFieldSectionCodec
import com.ditchoom.socket.http3.codec.QpackHeaderField
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.coroutineScope
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9114 §4.1.2, §4.2, §4.3: a malformed message is a **stream** error (`H3_MESSAGE_ERROR`), both roles, and a message
 * is never reported complete with bytes missing. Each row is one rule; each is delivered whole and split in two at every
 * byte, read both by [Http3Response.readFullBody] / [Http3ServerRequest.readFullBody] and by `nextBodyChunk` to its end.
 */
class Http3MalformedMessageTests {
    // --- wire helpers ----------------------------------------------------------------------------------------------

    private fun ints(buffer: ReadBuffer): List<Int> = (0 until buffer.remaining()).map { buffer.readByte().toInt() and 0xFF }

    private fun frame(frame: Http3Frame): List<Int> {
        val buf = BufferFactory.Default.allocate(1024)
        HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
        buf.resetForRead()
        return ints(buf)
    }

    private fun section(fields: List<QpackHeaderField>): ReadBuffer {
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).fold({ it }) { error("wire size not exact") }
        val buf = BufferFactory.Default.allocate(size.coerceAtLeast(1))
        QpackFieldSectionCodec.encode(buf, fields, EncodeContext.Empty)
        buf.resetForRead()
        return buf
    }

    private fun headers(vararg fields: Pair<String, String>) = frame(Http3Frame.Headers(section(fields.map { QpackHeaderField(it.first, it.second) })))

    private fun data(text: String): List<Int> {
        val buf = BufferFactory.Default.allocate(text.length.coerceAtLeast(1))
        buf.writeString(text, Charset.UTF8)
        buf.resetForRead()
        return frame(Http3Frame.Data(buf))
    }

    /** A DATA frame head promising [promised] bytes, followed by only [text]: the frame the peer then cuts short. */
    private fun dataCutShort(
        promised: Int,
        text: String,
    ): List<Int> = listOf(0x00, promised) + text.map { it.code }

    private fun chunk(bytes: List<Int>): ReadResult {
        val buf = BufferFactory.Default.allocate(bytes.size.coerceAtLeast(1))
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return ReadResult.Data(buf)
    }

    // --- scripted peer stream ----------------------------------------------------------------------------------------

    private sealed interface Ending {
        data object Fin : Ending

        data class Reset(
            val code: Long,
        ) : Ending
    }

    private class Peer(
        private val chunks: List<List<Int>>,
        private val ending: Ending,
        private val make: (List<Int>) -> ReadResult,
    ) : ByteStream,
        PeerSees {
        private val script = ArrayDeque(chunks.filter { it.isNotEmpty() })
        var resetCode: Long? = null
        var stopCode: Long? = null

        /** Whether the peer's FIN reached the endpoint: both directions then ended, and there is nothing left to reset. */
        var finDelivered = false
        override val isOpen: Boolean get() = true
        override val readPolicy: ReadPolicy = ReadPolicy.Bounded(15.seconds)
        override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

        override suspend fun read(deadline: Duration): ReadResult =
            script.removeFirstOrNull()?.let(make)
                ?: when (val e = ending) {
                    Ending.Fin -> ReadResult.End.also { finDelivered = true }
                    is Ending.Reset -> throw PeerStreamReset(e.code)
                }

        override suspend fun write(
            buffer: ReadBuffer,
            deadline: Duration,
        ): BytesWritten {
            val n = buffer.remaining()
            repeat(n) { buffer.readByte() }
            return BytesWritten(n)
        }

        override suspend fun close() = Unit

        override fun reset(code: Long) {
            resetCode = code
        }

        override fun stopped(code: Long) {
            stopCode = code
        }

        /** The code the endpoint ended the stream with, in either direction. */
        val endedWith: Long? get() = resetCode ?: stopCode
    }

    /** What reading a message to its end came to. */
    private sealed interface Outcome {
        data class Complete(
            val contentBytes: Int,
        ) : Outcome

        data class Failed(
            val error: Throwable,
        ) : Outcome

        /** The server rejected the message at its head: the handler never ran. */
        data object NotReached : Outcome
    }

    private enum class Read { Full, Chunks }

    private fun splits(bytes: List<Int>): List<List<List<Int>>> = listOf(listOf(bytes)) + (1 until bytes.size).map { listOf(bytes.subList(0, it), bytes.subList(it, bytes.size)) }

    // --- the rows ----------------------------------------------------------------------------------------------------

    /** One rule: the message's frames, how the stream ends, and the violation expected, or null for a message that is fine. */
    private class Row(
        val rule: String,
        val bytes: List<Int>,
        val ending: Ending = Ending.Fin,
        val violation: KClass<out Http3Violation>?,
        val method: String = "GET",
        /** The content a well-formed row delivers. */
        val content: Int = 0,
    )

    private val requestHead =
        arrayOf(":method" to "GET", ":scheme" to "https", ":authority" to "h.test", ":path" to "/")

    private fun request(vararg extra: Pair<String, String>) = headers(*requestHead, *extra)

    private val requestRows: List<Row> =
        listOf(
            Row("a plain request is fine", request(), violation = null),
            Row("te: trailers is the one te allowed", request("te" to "trailers"), violation = null),
            Row("upper-case field name", request("X-Custom" to "1"), violation = Http3Violation.FieldNameNotLowercase::class),
            Row("connection", request("connection" to "keep-alive"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("keep-alive", request("keep-alive" to "5"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("proxy-connection", request("proxy-connection" to "x"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("transfer-encoding", request("transfer-encoding" to "chunked"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("upgrade", request("upgrade" to "websocket"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("te other than trailers", request("te" to "gzip"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("duplicate :method", headers(":method" to "GET", ":method" to "POST", ":scheme" to "https", ":authority" to "h.test", ":path" to "/"), violation = Http3Violation.DuplicatePseudoHeader::class),
            Row("unknown pseudo-header", headers(":nope" to "1", *requestHead), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("a response pseudo-header in a request", headers(":status" to "200", *requestHead), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("pseudo-header after a regular field", headers(":method" to "GET", "accept" to "*/*", ":scheme" to "https", ":authority" to "h.test", ":path" to "/"), violation = Http3Violation.PseudoHeaderAfterRegularField::class),
            Row("content-length not a number", request("content-length" to "abc"), violation = Http3Violation.InvalidContentLength::class),
            Row("content-length negative", request("content-length" to "-1"), violation = Http3Violation.InvalidContentLength::class),
            Row("two different content-lengths", request("content-length" to "3", "content-length" to "4"), violation = Http3Violation.InvalidContentLength::class),
            Row("a CONNECT with :scheme", headers(":method" to "CONNECT", ":scheme" to "https", ":authority" to "h.test"), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("content-length 0, no content", request("content-length" to "0"), violation = null),
            Row("content-length 5 met by one DATA", request("content-length" to "5") + data("hello"), violation = null, content = 5),
            Row("content-length 5 met by two DATA", request("content-length" to "5") + data("he") + data("llo"), violation = null, content = 5),
            Row("content-length repeated and agreeing", request("content-length" to "5", "content-length" to "5") + data("hello"), violation = null, content = 5),
            Row("content longer than content-length", request("content-length" to "3") + data("hello"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("content longer than content-length, across frames", request("content-length" to "3") + data("he") + data("llo"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("content shorter than content-length at FIN", request("content-length" to "5") + data("he"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("no content at FIN under a content-length", request("content-length" to "5"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("content shorter than content-length before trailers", request("content-length" to "5") + data("he") + headers("x-t" to "1"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("a trailer section is fine", request() + data("hi") + headers("x-t" to "1"), violation = null, content = 2),
            Row("a pseudo-header in trailers", request() + data("hi") + headers(":path" to "/"), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("upper-case trailer name", request() + data("hi") + headers("X-T" to "1"), violation = Http3Violation.FieldNameNotLowercase::class),
            Row("connection-specific trailer", request() + data("hi") + headers("connection" to "close"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("FIN inside a DATA frame", request() + dataCutShort(5, "he"), violation = Http3Violation.FrameTruncatedAtEnd::class),
            Row("RESET inside a DATA frame", request() + dataCutShort(5, "he"), ending = Ending.Reset(0x1234), violation = Http3Violation.StreamResetByPeer::class),
            Row("RESET between frames", request() + data("hi"), ending = Ending.Reset(0x1234), violation = Http3Violation.StreamResetByPeer::class),
        )

    private fun response(
        vararg fields: Pair<String, String>,
    ) = headers(*fields)

    private val responseRows: List<Row> =
        listOf(
            Row("a plain response is fine", response(":status" to "200") + data("hi"), violation = null, content = 2),
            Row("upper-case field name", response(":status" to "200", "Content-Type" to "x"), violation = Http3Violation.FieldNameNotLowercase::class),
            Row("connection", response(":status" to "200", "connection" to "close"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("keep-alive", response(":status" to "200", "keep-alive" to "5"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("proxy-connection", response(":status" to "200", "proxy-connection" to "x"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("transfer-encoding", response(":status" to "200", "transfer-encoding" to "chunked"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("upgrade", response(":status" to "200", "upgrade" to "h2c"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("te in a response", response(":status" to "200", "te" to "gzip"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("duplicate :status", response(":status" to "200", ":status" to "200"), violation = Http3Violation.DuplicatePseudoHeader::class),
            Row("a request pseudo-header in a response", response(":status" to "200", ":method" to "GET"), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("pseudo-header after a regular field", response("server" to "x", ":status" to "200"), violation = Http3Violation.PseudoHeaderAfterRegularField::class),
            Row("a :status under 100", response(":status" to "99"), violation = Http3Violation.StatusNotNumeric::class),
            Row("a :status over 599", response(":status" to "600"), violation = Http3Violation.StatusNotNumeric::class),
            Row("content-length not a number", response(":status" to "200", "content-length" to "1x"), violation = Http3Violation.InvalidContentLength::class),
            Row("two different content-lengths", response(":status" to "200", "content-length" to "3", "content-length" to "4"), violation = Http3Violation.InvalidContentLength::class),
            Row("content-length 5 met", response(":status" to "200", "content-length" to "5") + data("he") + data("llo"), violation = null, content = 5),
            Row("content longer than content-length", response(":status" to "200", "content-length" to "3") + data("hello"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("content shorter than content-length at FIN", response(":status" to "200", "content-length" to "5") + data("he"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("no content at FIN under a content-length", response(":status" to "200", "content-length" to "5"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("content shorter than content-length before trailers", response(":status" to "200", "content-length" to "5") + data("he") + headers("x-t" to "1"), violation = Http3Violation.ContentLengthMismatch::class),
            Row("HEAD: content-length without content is legal", response(":status" to "200", "content-length" to "5"), violation = null, method = "HEAD"),
            Row("204: content-length without content is legal", response(":status" to "204", "content-length" to "5"), violation = null),
            Row("304: content-length without content is legal", response(":status" to "304", "content-length" to "5"), violation = null),
            Row("a 1xx is interim, the final response follows", response(":status" to "103", "content-length" to "9") + response(":status" to "200", "content-length" to "2") + data("hi"), violation = null, content = 2),
            Row("CONNECT 200 has no content-length to hold", response(":status" to "200", "content-length" to "5"), violation = null, method = "CONNECT"),
            Row("a trailer section is fine", response(":status" to "200") + data("hi") + headers("x-t" to "1"), violation = null, content = 2),
            Row("a pseudo-header in trailers", response(":status" to "200") + data("hi") + headers(":status" to "200"), violation = Http3Violation.UnexpectedPseudoHeader::class),
            Row("upper-case trailer name", response(":status" to "200") + data("hi") + headers("X-T" to "1"), violation = Http3Violation.FieldNameNotLowercase::class),
            Row("connection-specific trailer", response(":status" to "200") + data("hi") + headers("keep-alive" to "1"), violation = Http3Violation.ConnectionSpecificField::class),
            Row("FIN inside a DATA frame", response(":status" to "200") + dataCutShort(5, "he"), violation = Http3Violation.FrameTruncatedAtEnd::class),
            Row("RESET inside a DATA frame", response(":status" to "200") + dataCutShort(5, "he"), ending = Ending.Reset(0x1234), violation = Http3Violation.StreamResetByPeer::class),
            Row("RESET between frames", response(":status" to "200") + data("hi"), ending = Ending.Reset(0x1234), violation = Http3Violation.StreamResetByPeer::class),
        )

    // --- client role -------------------------------------------------------------------------------------------------

    private class ClientSinks {
        private fun sink() = Peer(emptyList(), Ending.Fin) { error("a sink is never read") }

        fun outgoing(): ArrayDeque<QuicSendStream> = ArrayDeque(listOf(FakeSend(2, sink()), FakeSend(6, sink()), FakeSend(10, sink())))
    }

    private suspend fun clientOutcome(
        row: Row,
        pieces: List<List<Int>>,
        read: Read,
    ): Pair<Outcome, Peer> {
        val peer = Peer(pieces, row.ending, ::chunk)
        var outcome: Outcome = Outcome.NotReached
        coroutineScope {
            val scope = FakeQuicConnection(ClientSinks().outgoing(), incoming = emptyList(), bidi = ArrayDeque(listOf(FakeStream(0, peer))))
            val connection = bootstrapClient(this, scope, TransportConfig())
            outcome =
                try {
                    val response = connection.request(Http3Request(method = row.method, authority = "h.test", path = "/"))
                    try {
                        Outcome.Complete(readContent(read, { response.readFullBody() }, { response.nextBodyChunk() }))
                    } finally {
                        response.close()
                    }
                } catch (e: Http3StreamException) {
                    Outcome.Failed(e)
                }
            assertNull(connection.connectionError.takeIf { row.violation != null && row.violation.isStreamError() }, "a malformed message is the stream's error, not the connection's")
        }
        return outcome to peer
    }

    private fun KClass<out Http3Violation>.isStreamError() = this != Http3Violation.FrameTruncatedAtEnd::class && this != Http3Violation.StreamResetByPeer::class

    private suspend fun readContent(
        read: Read,
        full: suspend () -> ReadBuffer,
        next: suspend () -> ReadBuffer?,
    ): Int =
        when (read) {
            Read.Full -> full().let { it.remaining() }
            Read.Chunks -> {
                var total = 0
                while (true) total += (next() ?: break).remaining()
                total
            }
        }

    private fun check(
        role: String,
        row: Row,
        pieces: List<List<Int>>,
        outcome: Outcome,
        peer: Peer,
        read: Read,
    ) {
        val where = "$role / ${row.rule} / read=$read / split at ${pieces.first().size}${if (pieces.size == 1) " (whole)" else ""}"
        val expected = row.violation
        when (outcome) {
            Outcome.NotReached -> fail("$where: the message was not read")
            is Outcome.Complete ->
                if (expected != null) {
                    fail("$where: reported complete with $outcome; expected ${expected.simpleName}")
                } else {
                    assertEquals(row.content, outcome.contentBytes, "$where: the content delivered")
                }
            is Outcome.Failed -> {
                if (expected == null) fail("$where: a well-formed message failed with ${outcome.error}")
                val violation = (outcome.error as Http3StreamException).violation
                assertIs<Http3Violation>(violation, where)
                assertEquals(expected, violation::class, "$where: $violation")
                if (violation.errorCode == Http3ErrorCode.MESSAGE_ERROR) {
                    // Once the peer's FIN has been read the stream is over in both directions, so there is nothing to reset.
                    if (!peer.finDelivered) assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith, "$where: a malformed message resets its stream with H3_MESSAGE_ERROR")
                }
            }
        }
    }

    private fun clientRows(rows: List<Row>) =
        recordedTest {
            for (row in rows) {
                for (pieces in splits(row.bytes)) {
                    for (read in Read.entries) {
                        val (outcome, peer) = clientOutcome(row, pieces, read)
                        check("client", row, pieces, outcome, peer, read)
                    }
                }
            }
        }

    @Test
    fun theClientHoldsEveryResponseRuleAtEveryByte() = clientRows(responseRows)

    // --- server role -------------------------------------------------------------------------------------------------

    private suspend fun serverOutcome(
        row: Row,
        pieces: List<List<Int>>,
        read: Read,
    ): Pair<Outcome, Peer> {
        val peer = Peer(pieces, row.ending, ::chunk)
        var outcome: Outcome = Outcome.NotReached
        val control =
            peerStream(2, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + frame(Http3Frame.Settings(listOf(Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L))))))
        coroutineScope {
            val sinks = ArrayDeque<QuicSendStream>(listOf(FakeSend(3, Peer(emptyList(), Ending.Fin) { error("sink") }), FakeSend(7, Peer(emptyList(), Ending.Fin) { error("sink") }), FakeSend(11, Peer(emptyList(), Ending.Fin) { error("sink") })))
            val connection = FakeQuicConnection(sinks, incoming = listOf(control, peerStream(0, peer)).let { kotlinx.coroutines.flow.flow { it.forEach { s -> emit(s) } } })
            val config = TransportConfig()
            Http3ServerConnection(this, QuicLink(connection, config), config, 0, onRequest = {
                outcome =
                    try {
                        Outcome.Complete(readContent(read, { request.readFullBody() }, { request.nextBodyChunk() }))
                    } catch (e: Http3StreamException) {
                        Outcome.Failed(e)
                    }
                // The handler saw the message; whatever it concluded, the server owns the stream's fate.
            }).serve()
            assertFalse(connection.closeErrorCode.isCompleted && row.violation?.isStreamError() == true, "${row.rule}: a malformed message must not close the connection")
        }
        return outcome to peer
    }

    @Test
    fun theServerHoldsEveryRequestRuleAtEveryByte() =
        recordedTest {
            for (row in requestRows) {
                for (pieces in splits(row.bytes)) {
                    for (read in Read.entries) {
                        val (outcome, peer) = serverOutcome(row, pieces, read)
                        // A request rejected at its HEADERS never reaches the handler: the stream's reset is the report.
                        if (outcome == Outcome.NotReached) {
                            val expected = row.violation ?: fail("${row.rule}: a well-formed request never reached the handler")
                            assertEquals(Http3ErrorCode.MESSAGE_ERROR, peer.endedWith, "${row.rule}: rejected at the head with ${expected.simpleName}")
                        } else {
                            check("server", row, pieces, outcome, peer, read)
                        }
                    }
                }
            }
        }

    // --- the head rules alone, which name the violation the exchange tests can only see as a reset ------------------

    private fun firstSectionOf(bytes: List<Int>): List<QpackHeaderField> {
        val buf = BufferFactory.Default.allocate(bytes.size)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        val head = HandwrittenHttp3FrameCodec.decode(buf, com.ditchoom.buffer.codec.DecodeContext.Empty) as Http3Frame.Headers
        return QpackFieldSectionCodec.decode(head.encodedFieldSection, com.ditchoom.buffer.codec.DecodeContext.Empty)
    }

    private fun violationOf(block: () -> Unit): KClass<out Http3Violation>? =
        try {
            block()
            null
        } catch (e: Http3StreamException) {
            e.violation::class
        }

    @Test
    fun theHeadRulesNameTheirViolation() {
        for (row in requestRows) {
            val fields = firstSectionOf(row.bytes)
            val got = violationOf { Http3MessageRules.request(fields) }
            if (got != null) assertEquals(row.violation, got, "request / ${row.rule}")
            if (row.violation == null) assertNull(got, "request / ${row.rule}")
        }
        for (row in responseRows) {
            val fields = firstSectionOf(row.bytes)
            val status = fields.first { it.name == ":status" }.value.toIntOrNull()
            if (status == null || status !in 100..599) continue
            val got = violationOf { Http3MessageRules.response(fields, status, row.method) }
            if (got != null) assertEquals(row.violation, got, "response / ${row.rule}")
            if (row.violation == null) assertNull(got, "response / ${row.rule}")
        }
    }
}
