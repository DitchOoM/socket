@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpCall
import com.ditchoom.http.Huffman
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.PrefixedInteger
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RecordedContent
import com.ditchoom.http.Scheme
import com.ditchoom.http.SecretFields
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.assertNoSecretsRecorded
import com.ditchoom.sansio.testkit.play
import com.ditchoom.sansio.testkit.startOn
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A recording of an HTTP/2 connection holds no credential, in Huffman code or not, however its header blocks arrived and wherever they
 * ended, and replays the same: the same frames, table hits and lengths.
 */
class Http2SecretsTest {
    // The others have the same characters in another order: as long, and as long in Huffman code.
    private val secrets =
        listOf("Basic YWRhOmNvcnJlY3QgaG9yc2U=", "sid=31d4d96e407aad42", "key~{9}|Zq", "sid=9f8e7d6c5b4a; Path=/; HttpOnly")
    private val others = secrets.map { it.reversed() }

    /** What one connection goes through: requests with these fields, then the server's bytes in pieces of [cut], then the link is lost. */
    private fun recorded(
        requests: List<List<Pair<String, String>>>,
        server: ByteArray,
        cut: Int,
        sent: SentBytes = SentBytes.Keep,
        uploads: List<Pair<String, String>> = emptyList(),
    ): Recorder<FromStart> {
        val transport = VirtualTransport(VirtualClock(), BufferFactory.managed())
        val recorder = Recorder(4.MiB, WhenFull.Stop)
        val hiding = FieldHiding.Compressed(SecretFields.Default.with(FieldName("X-Api-Key")), BufferFactory.managed())
        val h = Http2Session(H2Settings.Default, Scheme.Http, BufferFactory.managed(), hiding = hiding)
        val session = Session(h, Replaying.of(recorder, transport.clock, BufferFactory.managed(), sent))
        val run = session.startOn(transport)
        val link = transport.open()
        link.feed(buffer(serverHello))
        for (fields in requests) {
            val reply = Answer(session)
            val call =
                HttpCall<ReceivedHead>(
                    Http2Protocol.SEND,
                    request(Method.Get, "/", "host" to "example.test", *fields.toTypedArray()),
                    MessageContent.None,
                    reply,
                    h.client::send,
                    hiding,
                )
            session.reserve(call, { error("full") }, { error("ended") }) { reply.seq = it }
            val _ = session.submit(reply.seq)
        }
        if (uploads.isNotEmpty()) {
            val reply = Answer(session)
            val trailers = FieldList(BufferFactory.managed())
            for ((name, value) in uploads) trailers.add(FieldName(name), value)
            val content =
                RecordedContent(
                    session,
                    PiecesContent(BufferFactory.managed(), listOf("ab".encodeToByteArray()), trailers = trailers),
                    hiding,
                )
            val head = request(Method.Post, "/", "host" to "example.test")
            val call = HttpCall<ReceivedHead>(Http2Protocol.SEND, head, content, reply, h.client::send, hiding)
            session.reserve(call, { error("full") }, { error("ended") }) {
                reply.seq = it
                content.placed(it)
            }
            val _ = session.submit(reply.seq)
        }
        transport.advance(1_000)
        var at = 0
        while (at < server.size && !run.isOver) {
            val end = minOf(server.size, at + cut)
            link.feed(buffer(server.copyOfRange(at, end)))
            at = end
        }
        if (!run.isOver) link.lose()
        transport.advance(1_000)
        val played = play(recorder.recording(), Http2Protocol(BufferFactory.managed(), scheme = Scheme.Http))
        assertEquals(ReplayResult.Same, played.result, "$played")
        played.close()
        return recorder
    }

    @OptIn(InternalSansIoApi::class)
    private class Answer(
        private val session: Session,
    ) : Reply<Any> {
        var seq = Seq(-1)

        override fun ok(value: Any): Settle = session.settle(seq, OpResult(0))

        override fun failed(why: Failure): Settle = session.settle(seq, OpResult(0))
    }

    /** The same cookie again is one octet of an index, another one is not. */
    private fun asked(s: List<String>) =
        listOf(
            listOf("authorization" to s[0], "cookie" to s[1], "x-api-key" to s[2]),
            listOf("authorization" to s[0], "cookie" to s[1], "x-api-key" to s[2]),
            listOf("cookie" to s[3], "x-api-key" to s[2]),
            listOf("cookie" to s[1]),
            // As long as the one before in both forms, and not the same: no index may stand for it.
            listOf("cookie" to s[1].drop(1) + s[1].take(1), "x-api-key" to s[2]),
        )

    private fun check(
        cut: Int,
        server: (List<String>) -> ByteArray,
    ) {
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("http2-client/1", secrets, others) { recorded(asked(it), server(it), cut, sent) }
        }
    }

    private enum class Form { Raw, Coded }

    /** A string literal, coded whether that is shorter or not. */
    private fun string(
        text: String,
        form: Form,
    ): ByteArray {
        val out = BufferFactory.managed().allocate((4 * text.length + 16).bytes)
        if (form == Form.Coded) {
            PrefixedInteger.write(Huffman.encodedLength(text), 7, 0x80, out)
            Huffman.encode(text, out)
        } else {
            PrefixedInteger.write(text.length, 7, 0, out)
            for (c in text) out.writeByte(c.code.toByte())
        }
        return ByteArray(out.position()) { out[it] }
    }

    /** A field with a new name, added to the table. */
    private fun field(
        name: String,
        value: String,
        form: Form,
    ) = byteArrayOf(0x40) + string(name, form) + string(value, form)

    private fun block(s: List<String>) =
        status200 + field("set-cookie", s[3], Form.Coded) + field("set-cookie", s[1], Form.Raw) + field("x-api-key", s[2], Form.Coded) +
            field("x-note", "seen", Form.Coded)

    /** The block in frames of [each] octets: HEADERS, then CONTINUATION. */
    private fun frames(
        stream: Int,
        block: ByteArray,
        each: Int,
        flags: Int = END_STREAM,
    ): ByteArray {
        var all = ByteArray(0)
        var at = 0
        while (true) {
            val end = minOf(block.size, at + each)
            val last = if (end == block.size) END_HEADERS else 0
            all += frame(if (at == 0) HEADERS else CONTINUATION, last or (if (at == 0) flags else 0), stream, block.copyOfRange(at, end))
            at = end
            if (at == block.size) return all
        }
    }

    // The second response names the table's entries: they must be where they were.
    private fun responses(s: List<String>) =
        frames(1, block(s), 4096) + frames(3, status200 + byteArrayOf(0xBE.toByte(), 0xBF.toByte(), 0xC0.toByte(), 0xC1.toByte()), 4096) +
            frames(5, block(s), 11)

    @Test
    fun responsesInPiecesOfEachSize() {
        for (cut in listOf(1, 2, 7, 64, 4096)) check(cut) { responses(it) }
    }

    // Twelve tests, each the lengths that leave one remainder: one test over every length took 3 s in Node and more in a browser run, which
    // gives a test 2 s (that limit stays).
    private fun responsesThatEndAtEveryTwelfthByte(from: Int) {
        for (length in from..responses(secrets).size step 12) check(23) { responses(it).copyOf(length) }
    }

    @Test
    fun responsesThatEndAtEachByte0() = responsesThatEndAtEveryTwelfthByte(0)

    @Test
    fun responsesThatEndAtEachByte1() = responsesThatEndAtEveryTwelfthByte(1)

    @Test
    fun responsesThatEndAtEachByte2() = responsesThatEndAtEveryTwelfthByte(2)

    @Test
    fun responsesThatEndAtEachByte3() = responsesThatEndAtEveryTwelfthByte(3)

    @Test
    fun responsesThatEndAtEachByte4() = responsesThatEndAtEveryTwelfthByte(4)

    @Test
    fun responsesThatEndAtEachByte5() = responsesThatEndAtEveryTwelfthByte(5)

    @Test
    fun responsesThatEndAtEachByte6() = responsesThatEndAtEveryTwelfthByte(6)

    @Test
    fun responsesThatEndAtEachByte7() = responsesThatEndAtEveryTwelfthByte(7)

    @Test
    fun responsesThatEndAtEachByte8() = responsesThatEndAtEveryTwelfthByte(8)

    @Test
    fun responsesThatEndAtEachByte9() = responsesThatEndAtEveryTwelfthByte(9)

    @Test
    fun responsesThatEndAtEachByte10() = responsesThatEndAtEveryTwelfthByte(10)

    @Test
    fun responsesThatEndAtEachByte11() = responsesThatEndAtEveryTwelfthByte(11)

    @Test
    fun blocksThatCannotBeDecodedOrAreMalformed() {
        val tail = { s: List<String> -> field("set-cookie", s[3], Form.Coded) + field("x-api-key", s[2], Form.Raw) }
        // Padding of zeros: no valid Huffman code.
        check(4096) { s ->
            val coded = string(s[1] + "0", Form.Coded)
            coded[coded.size - 1] = 0
            frames(1, status200 + byteArrayOf(0x40) + string("set-cookie", Form.Raw) + coded + tail(s), 4096)
        }
        // A string that is longer than its block.
        check(4096) { s ->
            frames(
                1,
                status200 + byteArrayOf(0x40) + string("cookie", Form.Raw) + byteArrayOf(0x7E) + s[3].encodeToByteArray(),
                4096,
            )
        }
        // An index the table does not have, a table size where none may stand.
        check(4096) { s -> frames(1, status200 + tail(s) + byteArrayOf(0xFE.toByte()) + tail(s), 4096) }
        check(4096) { s -> frames(1, status200 + byteArrayOf(0x20) + tail(s), 4096) }
        // A value no field may have.
        for (form in Form.entries) {
            check(4096) { s -> frames(1, status200 + field("set-cookie", "a\u0001" + s[3], form) + tail(s), 4096) }
            check(4096) { s -> frames(1, status200 + field("set-cookie", s[3] + " ", form) + tail(s), 4096) }
        }
        // More than a head may be.
        for (form in Form.entries) {
            check(65_536) { s -> frames(1, status200 + field("set-cookie", s[3].repeat(3_000), form) + tail(s), 16_384) }
        }
        // Frames that fail before their block is read: on stream 0, with too much padding, a pushed request, inside another block.
        check(4096) { s -> frames(0, block(s), 4096) }
        check(4096) { s -> frame(HEADERS, END_HEADERS or PADDED, 1, byteArrayOf(-1) + block(s)) }
        check(4096) { s -> frame(PUSH_PROMISE, END_HEADERS, 1, byteArrayOf(0, 0, 0, 2) + block(s)) }
        check(4096) { s -> frame(HEADERS, 0, 1, block(s)) + frames(3, block(s), 4096) }
    }

    @Test
    fun aHeadOfManyFrames() {
        val long = { s: List<String> -> listOf(listOf("cookie" to s[3].repeat(300), "authorization" to s[0].repeat(200))) }
        assertNoSecretsRecorded("http2-client/1", secrets, others) { recorded(long(it), ByteArray(0), 1) }
    }

    @Test
    fun theTrailersOfAnUpload() {
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("http2-client/1", secrets, others) {
                recorded(emptyList(), ByteArray(0), 1, sent, listOf("x-sum" to "ok", "x-api-key" to it[2]))
            }
        }
    }
}
