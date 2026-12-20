package com.ditchoom.http.h1.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.ContentFramingMismatch
import com.ditchoom.http.h1.H1Frame
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.H1Violation
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.h1.TrailersNeedChunked
import com.ditchoom.http.h1.UpgradeMismatch
import com.ditchoom.http.h1.testkit.Http1ClientFactory
import com.ditchoom.http.h1.testkit.LoggedEngine
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * How an HTTP/1.1 client frames the request it writes (RFC 9112 sections 6 and 7, RFC 9110 section 10.1.1):
 *
 * - content with no length is sent chunked, with its trailers, and survives an outlet with no room without losing a byte;
 * - a source that fails mid-body never writes the last chunk, so the server sees a cut message;
 * - Content-Length is held to its word (too many bytes, too few, trailers on a length-framed body fail), and framing and content that
 *   disagree are refused before anything is sent (including the request line of a CONNECT, which carries no content);
 * - `Expect: 100-continue` holds the content until the interim answer or the wait passes, and a final answer first sends no content
 *   and closes the connection.
 *
 * An engine subclasses it once with a [Http1ClientFactory].
 */
abstract class Http1RequestFramingContract(
    private val clients: Http1ClientFactory,
) {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = clients.create(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedEngine(client, log))

    private fun get(target: String = "/") = requestHead(Method.Get, target, "Host" to "h")

    @Test
    fun contentWithoutALengthIsChunkedWithTrailers() {
        val trailers = FieldList(BufferFactory.managed()).also { it.add(FieldName("x-sum"), "9") }
        val body = ScriptedContent(listOf("Wiki", "pedia"), trailers)
        client.send(requestHead(Method.Post, "/up", "Host" to "h"), body, events)
        h.room(Int.MAX_VALUE)
        assertEquals(
            "POST /up HTTP/1.1\r\nhost: h\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n0\r\nx-sum: 9\r\n\r\n",
            h.written(),
        )
        assertTrue(body.finished)
    }

    @Test
    fun contentThatThrowsMidBodyNeverWritesTheLastChunkSoTheServerSeesACutMessage() {
        val bug = IllegalStateException("the upload source failed")
        client.send(requestHead(Method.Post, "/up", "Host" to "h"), ThrowsAfterOnePiece("Wiki", bug), events)
        val thrown = runCatching { h.room(Int.MAX_VALUE) }.exceptionOrNull()
        assertSame(bug, thrown, "the source's own failure ends the connection, which is how HTTP/1.1 cuts a message")
        assertEquals("POST /up HTTP/1.1\r\nhost: h\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki", h.written())
    }

    @Test
    fun chunkedContentSurvivesAStarvedOutletWithoutLosingAByte() {
        val body = ScriptedContent(listOf("Wiki", "pedia", "in", "chunks."))
        client.send(requestHead(Method.Put, "/c", "Host" to "h"), body, events)
        val head = "PUT /c HTTP/1.1\r\nhost: h\r\ntransfer-encoding: chunked\r\n\r\n"
        h.room(head.length)
        val got = StringBuilder(h.written())
        var room = 0
        while (!body.finished && room < 200) {
            h.room(++room % 9)
            got.append(h.written())
        }
        assertEquals(
            "PUT /c HTTP/1.1\r\nhost: h\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n2\r\nin\r\n7\r\nchunks.\r\n0\r\n\r\n",
            got.toString(),
        )
    }

    @Test
    fun contentLengthIsHeldToItsWord() {
        client.send(requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "3"), ScriptedContent(listOf("abcd")), events)
        assertFailsWith<ContentLengthMismatch> { h.room(Int.MAX_VALUE) }
        val c = clients.create(H1Settings.Default)
        c.send(
            requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "5"),
            ScriptedContent(listOf("ab")),
            LoggedResponse(EventLog()),
        )
        assertFailsWith<ContentLengthMismatch> { MachineHarness(c).room(Int.MAX_VALUE) }
        val t = FieldList(BufferFactory.managed()).also { it.add(FieldName("x"), "1") }
        val c2 = clients.create(H1Settings.Default)
        c2.send(
            requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "1"),
            ScriptedContent(listOf("a"), t),
            LoggedResponse(EventLog()),
        )
        assertFailsWith<TrailersNeedChunked> { MachineHarness(c2).room(Int.MAX_VALUE) }
    }

    @Test
    fun framingAndContentThatDisagreeAreRefusedBeforeAnythingIsSent() {
        assertFailsWith<ContentFramingMismatch> {
            client.send(requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "3"), RequestContent.None, events)
        }
        assertFailsWith<ContentFramingMismatch> {
            client.send(
                requestHead(Method.Post, "/", "Host" to "h", "Transfer-Encoding" to "gzip, chunked"),
                ScriptedContent(listOf("a")),
                events,
            )
        }
        assertFailsWith<ContentFramingMismatch> {
            client.send(requestHead(Method.Post, "/", "Host" to "h", version = HttpVersion.Http10), ScriptedContent(listOf("a")), events)
        }
        assertFailsWith<ContentFramingMismatch> {
            client.send(
                requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "1", "Content-Length" to "2"),
                ScriptedContent(listOf("a")),
                events,
            )
        }

        // RFC 9110 section 9.3.6: a CONNECT request has no content, so no body and no length or coding is declared.
        fun connect(vararg extra: Pair<String, String>) = requestHead(Method.Connect, "h:443", "Host" to "h:443", *extra)
        assertFailsWith<ContentFramingMismatch> {
            client.upgrade(connect(), ScriptedContent(listOf("a")), events, RecordingMachine(log))
        }
        assertFailsWith<ContentFramingMismatch> {
            client.upgrade(connect("Content-Length" to "0"), RequestContent.None, events, RecordingMachine(log))
        }
        assertFailsWith<ContentFramingMismatch> {
            client.upgrade(connect("Transfer-Encoding" to "chunked"), RequestContent.None, events, RecordingMachine(log))
        }
        assertFailsWith<UpgradeMismatch> {
            client.send(requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket"), RequestContent.None, events)
        }
        assertFailsWith<UpgradeMismatch> { client.upgrade(get(), RequestContent.None, events, RecordingMachine(log)) }
        assertEquals(Begun.Started, client.send(get(), RequestContent.None, events), "a refused begin changed nothing")
    }

    @Test
    fun expectContinueHoldsTheContentUntil100() {
        val body = ScriptedContent(listOf("data"))
        client.send(requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"), body, events)
        h.room(Int.MAX_VALUE)
        assertEquals("POST / HTTP/1.1\r\nhost: h\r\ncontent-length: 4\r\nexpect: 100-continue\r\n\r\n", h.written())
        assertEquals(Next.wakeAt(Nanos(500.milliseconds.inWholeNanoseconds)), h.lastNext)
        h.feed("HTTP/1.1 100 Continue\r\n\r\n")
        assertEquals("data", h.written())
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        assertEquals("head 100  Framing.None;head 200 [content-length=0] Framing.length(0);", log.transcript().substringBefore("message"))
        assertEquals(Begun.Started, client.send(get(), RequestContent.None, events))
    }

    @Test
    fun expectContinueSendsAnywayWhenTheWaitPasses() {
        val body = ScriptedContent(listOf("data"))
        client.send(requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"), body, events)
        h.room(Int.MAX_VALUE)
        h.discardOutput()
        h.advance(500.milliseconds.inWholeNanoseconds - 1)
        assertEquals("", h.written())
        h.advance(1)
        assertEquals("data", h.written())
    }

    @Test
    fun aFinalAnswerBeforeTheContentClosesTheConnectionAndSendsNoContent() {
        val body = ScriptedContent(listOf("data"))
        client.send(requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "4", "Expect" to "100-continue"), body, events)
        h.room(Int.MAX_VALUE)
        h.discardOutput()
        h.feed("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n\r\n")
        assertEquals("|Finished|", h.writtenHex(), "content never sent; the connection closes since the request was not whole")
        assertEquals(Begun.Closed, client.send(get(), RequestContent.None, events))
    }

    /** Content that offers [piece] once and throws [bug] when asked again. */
    private class ThrowsAfterOnePiece(
        piece: String,
        private val bug: Throwable,
    ) : RequestContent {
        private val body = ConstantBody(wire(piece))
        private var offered = false

        override fun writeTo(out: ContentOutlet) {
            if (offered) throw bug
            val segments = body.segments()
            if (out.piece(segments) == Put.Taken) offered = true else segments.close()
        }
    }
}
