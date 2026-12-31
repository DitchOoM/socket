@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpCall
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RecordedContent
import com.ditchoom.http.SecretFields
import com.ditchoom.http.h1.testkit.requestHead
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
import kotlin.test.assertTrue

/** A recording of an HTTP/1.1 connection holds no credential, however the head arrived and wherever it ended, and replays the same. */
class Http1SecretsTest {
    // The others have the same characters in another order: as long, and as long in Huffman code.
    private val secrets =
        listOf("Basic YWRhOmNvcnJlY3QgaG9yc2U=", "sid=31d4d96e407aad42", "key~{9}|Zq", "sid=9f8e7d6c5b4a; Path=/; HttpOnly")
    private val others = secrets.map { it.reversed() }

    /** What the peer was given, for a link that lends [recorded]'s `room` at a time. */
    private val wire = StringBuilder()

    /** What one connection goes through: requests with these fields, then the server's bytes in pieces of [cut], then the link is lost. */
    private fun recorded(
        requests: List<List<Pair<String, String>>>,
        server: String,
        cut: Int,
        sent: SentBytes = SentBytes.Keep,
        uploads: List<Pair<String, String>> = emptyList(),
        room: Int = Int.MAX_VALUE,
    ): Recorder<FromStart> {
        wire.setLength(0)
        val transport = VirtualTransport(VirtualClock(), BufferFactory.managed())
        val recorder = Recorder(4.MiB, WhenFull.Stop)
        val hiding = FieldHiding.Plain(SecretFields.Default.with(FieldName("X-Api-Key")), BufferFactory.managed())
        val h = Http1Session(H1Settings.Default, BufferFactory.managed(), hiding = hiding)
        val session = Session(h, Replaying.of(recorder, transport.clock, BufferFactory.managed(), sent))
        val run = session.startOn(transport)
        val link = if (room == Int.MAX_VALUE) transport.open() else transport.open(room)
        for (fields in requests) {
            val reply = Answer(session)
            val call =
                HttpCall<ReceivedResponse>(
                    Http1Protocol.SEND,
                    requestHead(Method.Get, "/", "host" to "example.test", *fields.toTypedArray()),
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
            val head = requestHead(Method.Post, "/", "host" to "example.test", "transfer-encoding" to "chunked")
            val call = HttpCall<ReceivedResponse>(Http1Protocol.SEND, head, content, reply, h.client::send, hiding)
            session.reserve(call, { error("full") }, { error("ended") }) {
                reply.seq = it
                content.placed(it)
            }
            val _ = session.submit(reply.seq)
        }
        transport.advance(1_000)
        if (room != Int.MAX_VALUE) {
            repeat(3) {
                wire.append(link.written())
                link.room(room)
            }
            wire.append(link.written())
        }
        var at = 0
        while (at < server.length && !run.isOver) {
            val end = minOf(server.length, at + cut)
            link.feed(server.substring(at, end))
            at = end
        }
        if (!run.isOver) link.lose()
        transport.advance(1_000)
        val played = play(recorder.recording(), Http1Protocol(BufferFactory.managed()))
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

    private fun asked(s: List<String>) = listOf(listOf("Authorization" to s[0], "cookie" to s[1], "x-api-key" to s[2], "x-note" to "seen"))

    private fun check(
        cut: Int,
        server: (List<String>) -> String,
    ) {
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("http1-client/1", secrets, others) { recorded(asked(it), server(it), cut, sent) }
        }
    }

    private fun response(s: List<String>) =
        "HTTP/1.1 200 OK\r\nset-cookie: ${s[3]}\r\nSet-Cookie:${s[1]}\r\ntransfer-encoding: chunked\r\n\r\n" +
            "5\r\nhello\r\n0\r\nx-api-key: ${s[2]}\r\n\r\n"

    @Test
    fun aResponseInPiecesOfEachSize() {
        for (cut in listOf(1, 2, 7, 64, 4096)) check(cut) { response(it) }
    }

    // Six tests, each the lengths that leave this remainder: one test over every length took more than a browser run's 2 s per test
    // (the loop of a browser run is slower than Node's by the timer's 4 ms floor at each suspension), and the limit stays where it is.
    private fun aResponseThatEndsAtEachSixthByte(from: Int) {
        for (length in from..response(secrets).length step 6) check(19) { response(it).substring(0, length) }
    }

    @Test
    fun aResponseThatEndsAtEachByte0() = aResponseThatEndsAtEachSixthByte(0)

    @Test
    fun aResponseThatEndsAtEachByte1() = aResponseThatEndsAtEachSixthByte(1)

    @Test
    fun aResponseThatEndsAtEachByte2() = aResponseThatEndsAtEachSixthByte(2)

    @Test
    fun aResponseThatEndsAtEachByte3() = aResponseThatEndsAtEachSixthByte(3)

    @Test
    fun aResponseThatEndsAtEachByte4() = aResponseThatEndsAtEachSixthByte(4)

    @Test
    fun aResponseThatEndsAtEachByte5() = aResponseThatEndsAtEachSixthByte(5)

    @Test
    fun headsAConnectionRefuses() {
        check(4096) { "HTTP/1.1 2x0 OK\r\nset-cookie: ${it[3]}\r\n\r\n" }
        check(4096) { "HTTP/1.1 200 OK\r\nset-cookie : ${it[3]}\r\n\r\n" }
        check(4096) { "HTTP/1.1 200 OK\r\nset-cookie: a\u0001${it[3]}\r\nset-cookie: ${it[1]}\r\n\r\n" }
        check(4096) { "HTTP/1.1 200 OK\r\nset-cookie: a\r\n ${it[3]}\r\n\r\n" }
        // A second response nobody asked for.
        check(4096) { "HTTP/1.1 204 No Content\r\n\r\nHTTP/1.1 200 OK\r\nset-cookie: ${it[3]}\r\n\r\n" }
    }

    /** A head larger than the room a link lends goes out whole, its secrets are not in the recording, and the recording replays. */
    @Test
    fun aHeadLargerThanTheRoomWithSecrets() {
        val pad = "v".repeat(20_000)
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("http1-client/1", secrets, others) {
                val request = asked(it).map { fields -> fields + ("x-pad" to pad) }
                recorded(request, "", 4096, sent, room = 16 * 1024).also { _ ->
                    assertTrue(wire.contains(pad) && wire.contains(it[1]) && wire.endsWith("\r\n\r\n"), "${wire.length} bytes")
                }
            }
        }
    }

    @Test
    fun theTrailersOfAnUpload() {
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("http1-client/1", secrets, others) {
                recorded(emptyList(), "", 1, sent, listOf("x-sum" to "ok", "x-api-key" to it[2]))
            }
        }
    }
}
