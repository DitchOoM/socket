package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Status
import com.ditchoom.http.h1.testkit.RecordingMachine
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.EventLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The server connection's behaviour, request by request, on the scripted link. */
class ServerTest {
    private val ok = responseHead(Status.Ok, "Content-Length" to "2")

    @Test
    fun aGetIsHandedUpAndItsResponseWrittenWithTheConnectionKept() {
        val rig = ServerRig()
        rig.h.feed("GET /a HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(
            "request 0 GET /a HTTP/1.1 [host=h] Framing.None;message();" +
                "content 0 Failure/End/ByPeer/PeerFinished trailers=;",
            rig.log.transcript(),
        )
        assertEquals(Answered.Taken, rig.server.respond(rig.requests.exchanges[0], ok, ScriptedContent(listOf("hi"))))
        rig.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nhi", rig.h.written())
        assertEquals("exchange 0 Failure/End/ByUs/WeFinished;", rig.requests.ended.toString())
        rig.h.feed("GET /b HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.server.respond(rig.requests.exchanges[1], responseHead(Status.NoContent), MessageContent.None)
        rig.h.flush()
        assertEquals("HTTP/1.1 204 No Content\r\n\r\n", rig.h.written(), "the connection is reused")
    }

    @Test
    fun pipelinedRequestsAreAnsweredInTheirOrderWhateverOrderTheAnswersCome() {
        val rig = ServerRig()
        rig.h.feed("GET /1 HTTP/1.1\r\nHost: h\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\nGET /3 HTTP/1.1\r\nHost: h\r\n\r\n")
        val (one, two, three) = rig.requests.exchanges
        rig.server.respond(three, responseHead(Status.Ok, "Content-Length" to "1"), ScriptedContent(listOf("3")))
        rig.server.respond(two, responseHead(Status.Ok, "Content-Length" to "1"), ScriptedContent(listOf("2")))
        rig.h.flush()
        assertEquals("", rig.h.written(), "nothing goes out before the first request's answer")
        rig.server.respond(one, responseHead(Status.Ok, "Content-Length" to "1"), ScriptedContent(listOf("1")))
        rig.h.flush()
        val r = "HTTP/1.1 200 OK\r\ncontent-length: 1\r\n\r\n"
        assertEquals("${r}1${r}2${r}3", rig.h.written())
        assertEquals(3, rig.requests.ends.size)
    }

    @Test
    fun responsesWithoutAFramingFieldAreFramedByTheConnection() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val (a, b) = rig.requests.exchanges
        val trailers = FieldList(BufferFactory.managed()).also { it.add(FieldName("x-sum"), "9") }
        rig.server.respond(a, responseHead(Status.Ok), MessageContent.None)
        rig.server.respond(b, responseHead(Status.Ok), ScriptedContent(listOf("Wiki", "pedia"), trailers))
        rig.h.flush()
        assertEquals(
            "HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n" +
                "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n0\r\nx-sum: 9\r\n\r\n",
            rig.h.written(),
        )
    }

    @Test
    fun responseContentThatThrowsMidBodyNeverWritesTheLastChunkSoTheClientSeesACutMessage() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val bug = IllegalStateException("the response source failed")
        val thrown =
            runCatching {
                rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok), ThrowsAfterOnePiece("Wiki", bug))
                rig.h.flush()
                rig.h.flush()
            }.exceptionOrNull()
        assertSame(bug, thrown, "the source's own failure ends the connection, which is how HTTP/1.1 cuts a message")
        assertEquals("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki", rig.h.written())
    }

    @Test
    fun responseContentThatThrowsShortOfItsContentLengthWritesNoMore() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val bug = IllegalStateException("the response source failed")
        val thrown =
            runCatching {
                rig.server.respond(
                    rig.requests.exchanges[0],
                    responseHead(Status.Ok, "Content-Length" to "8"),
                    ThrowsAfterOnePiece("Wiki", bug),
                )
                rig.h.flush()
                rig.h.flush()
            }.exceptionOrNull()
        assertSame(bug, thrown)
        assertEquals("HTTP/1.1 200 OK\r\ncontent-length: 8\r\n\r\nWiki", rig.h.written())
    }

    @Test
    fun anHttp10ClientIsAnsweredWithoutChunkingAndClosedUnlessItKeptAlive() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.0\r\n\r\n")
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok), ScriptedContent(listOf("all")))
        rig.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\nconnection: close\r\n\r\nall|Finished|", hexToText(rig.h.writtenHex()))

        val kept = ServerRig()
        kept.h.feed("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n")
        kept.server.respond(kept.requests.exchanges[0], ok, ScriptedContent(listOf("hi")))
        kept.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: keep-alive\r\n\r\nhi", kept.h.written())
        kept.h.feed("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n")
        assertEquals(2, kept.requests.exchanges.size, "the connection carries the next request")
        assertFailsWith<ContentFramingMismatch> {
            kept.server.respond(
                kept.requests.exchanges[1],
                responseHead(Status.Ok, "Transfer-Encoding" to "chunked"),
                ScriptedContent(listOf("x")),
            )
        }
    }

    @Test
    fun connectionCloseOnTheRequestClosesAfterItsResponseAndNothingAfterItIsRead() {
        val rig = ServerRig(answer = answerWith("ok"))
        rig.h.feed("GET /1 HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(1, rig.requests.exchanges.size, "RFC 9112 §9.6: no request after close is processed")
        assertEquals(
            "HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\nok|Finished|",
            hexToText(rig.h.writtenHex()),
        )
    }

    @Test
    fun connectionCloseOnTheResponseClosesAfterIt() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.server.respond(
            rig.requests.exchanges[0],
            responseHead(Status.Ok, "Connection" to "close", "Content-Length" to "0"),
            MessageContent.None,
        )
        rig.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\nconnection: close\r\ncontent-length: 0\r\n\r\n|Finished|", hexToText(rig.h.writtenHex()))
        rig.h.finish()
        assertTrue(
            rig.log.transcript().endsWith(";end(Failure/End/ByPeer/PeerFinished);"),
            rig.log.transcript(),
        )
    }

    @Test
    fun headAnd204And304CarryNoContent() {
        val rig = ServerRig()
        rig.h.feed("HEAD / HTTP/1.1\r\nHost: h\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val (a, b, c) = rig.requests.exchanges
        // A response to HEAD: the handler's content is dropped, the head is what GET's would be (RFC 9110 section 9.3.2).
        rig.server.respond(a, responseHead(Status.Ok, "Content-Length" to "50"), ScriptedContent(listOf("hi")))
        // A 204 or a 304 with content is the handler's mistake: refused, nothing written, and the exchange can still be answered.
        assertFailsWith<ContentFramingMismatch> { rig.server.respond(b, responseHead(Status.NoContent), ScriptedContent(listOf("hi"))) }
        assertFailsWith<ContentFramingMismatch> { rig.server.respond(c, responseHead(Status.NotModified), ScriptedContent(listOf("hi"))) }
        assertFailsWith<ContentFramingMismatch> {
            rig.server.respond(b, responseHead(Status.NoContent, "Content-Length" to "0"), MessageContent.None)
        }
        rig.server.respond(b, responseHead(Status.NoContent), MessageContent.None)
        rig.server.respond(c, responseHead(Status.NotModified, "ETag" to "\"x\""), MessageContent.None)
        rig.h.flush()
        assertEquals(
            "HTTP/1.1 200 OK\r\ncontent-length: 50\r\n\r\nHTTP/1.1 204 No Content\r\n\r\nHTTP/1.1 304 Not Modified\r\netag: \"x\"\r\n\r\n",
            rig.h.written(),
        )
        assertEquals(
            "HTTP/1.1 200 OK\r\ncontent-length: 50\r\n\r\nHTTP/1.1 204 No Content\r\n\r\nHTTP/1.1 304 Not Modified\r\netag: \"x\"\r\n\r\n",
            rig.h.written(),
        )
    }

    @Test
    fun requestContentIsHandedUpByLengthAndChunkedWithTrailers() {
        val out =
            assertServerSameAtEverySplit(
                "content",
                "POST /a HTTP/1.1\r\nHost: h\r\nContent-Length: 5\r\n\r\nhello" +
                    "POST /b HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n5;x=1\r\npedia\r\n0\r\nX-Sum: 9\r\n\r\n",
            )
        assertTrue(out.contains("message(68656c6c6f);content 0 Failure/End/ByPeer/PeerFinished"), out)
        assertTrue(
            out.contains(
                "message(57696b697065646961);content 1 Failure/End/ByPeer/PeerFinished trailers=[x-sum=9]",
            ),
            out,
        )
        assertTrue(
            out.contains(
                "end(Failure/End/ByPeer/PeerFinished);\nexchanges: exchange 0 Failure/End/ByUs/WeFinished;exchange 1 Failure/End/ByUs/WeFinished;",
            ),
            out,
        )
    }

    @Test
    fun expect100ContinueIsAnsweredOnceTheRequestIsTheOneBeingAnswered() {
        val rig = ServerRig()
        rig.h.feed("PUT / HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n")
        assertEquals("HTTP/1.1 100 Continue\r\n\r\n", rig.h.written())
        rig.h.feed("abc")
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Created, "Content-Length" to "0"), MessageContent.None)
        rig.h.flush()
        assertEquals("HTTP/1.1 201 Created\r\ncontent-length: 0\r\n\r\n", rig.h.written(), "the content came: the connection is kept")
    }

    @Test
    fun aFinalAnswerBeforeTheContinueClosesTheConnectionAfterIt() {
        val rig =
            ServerRig(answer = { server, _, exchange ->
                server.respond(exchange, responseHead(Status.ContentTooLarge, "Content-Length" to "0"), MessageContent.None)
            })
        rig.h.feed("PUT / HTTP/1.1\r\nHost: h\r\nContent-Length: 999\r\nExpect: 100-continue\r\n\r\n")
        assertEquals(
            "HTTP/1.1 413 Content Too Large\r\ncontent-length: 0\r\nconnection: close\r\n\r\n|Finished|",
            hexToText(rig.h.writtenHex()),
        )
        assertTrue(rig.log.transcript().contains("content 0 Failure/End/ByUs/WeFinished"), rig.log.transcript())
    }

    @Test
    fun anHttp10ExpectationIsIgnored() {
        val rig = ServerRig()
        rig.h.feed("PUT / HTTP/1.0\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n")
        assertEquals("", rig.h.written())
    }

    @Test
    fun anUpgradeSwitchesAfterTheRequestAndEveryLaterByteGoesAbove() {
        val log = EventLog()
        val rig = ServerRig()
        rig.h.feed("GET /chat HTTP/1.1\r\nHost: h\r\nUpgrade: websocket\r\nConnection: upgrade\r\n\r\n")
        val above = RecordingMachine(log)
        assertFailsWith<UpgradeMismatch> {
            rig.server.respond(rig.requests.exchanges[0], responseHead(Status.SwitchingProtocols), MessageContent.None)
        }
        assertEquals(
            Answered.Taken,
            rig.server.switchTo(
                rig.requests.exchanges[0],
                responseHead(
                    Status.SwitchingProtocols,
                    "Upgrade" to "websocket",
                    "Connection" to "upgrade",
                ),
                above,
            ),
        )
        rig.h.flush()
        assertEquals("HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nconnection: upgrade\r\n\r\n", rig.h.written())
        rig.h.feed("frame")
        assertEquals("above opened;", log.transcript().substringBefore("partial"))
        assertTrue(log.transcript().contains("partial(6672616d65)"), log.transcript())
        assertEquals("exchange 0 Failure/End/ByUs/WeFinished;", rig.requests.ended.toString())
    }

    @Test
    fun aDeclinedUpgradeKeepsTheConnectionForTheNextRequest() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\nUpgrade: h2c\r\n\r\n")
        rig.server.respond(rig.requests.exchanges[0], ok, ScriptedContent(listOf("no")))
        rig.h.flush()
        rig.h.discardOutput()
        rig.h.feed("GET /next HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(2, rig.requests.exchanges.size)
    }

    @Test
    fun connectSwitchesOnA2xxAndRefusesFraming() {
        val log = EventLog()
        val rig = ServerRig()
        rig.h.feed("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n")
        val x = rig.requests.exchanges[0]
        assertFailsWith<UpgradeMismatch> { rig.server.respond(x, responseHead(Status.Ok), MessageContent.None) }
        assertFailsWith<ContentFramingMismatch> {
            rig.server.switchTo(
                x,
                responseHead(Status.Ok, "Content-Length" to "0"),
                RecordingMachine(log),
            )
        }
        rig.server.switchTo(x, responseHead(Status.Ok), RecordingMachine(log))
        rig.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\n\r\n", rig.h.written())
        rig.h.feed("tls")
        assertTrue(log.transcript().contains("partial(746c73)"), log.transcript())
    }

    @Test
    fun aRequestThatCannotSwitchIsRefusedASwitch() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        assertFailsWith<UpgradeMismatch> {
            rig.server.switchTo(rig.requests.exchanges[0], responseHead(Status.SwitchingProtocols), RecordingMachine(EventLog()))
        }
        val ten = ServerRig()
        ten.h.feed("GET / HTTP/1.0\r\nUpgrade: websocket\r\n\r\n")
        assertFailsWith<UpgradeMismatch> {
            ten.server.switchTo(ten.requests.exchanges[0], responseHead(Status.SwitchingProtocols), RecordingMachine(EventLog()))
        }
    }

    @Test
    fun answeringTwiceOrAnExchangeNeverReadThrowsAndAClosedConnectionAnswersClosed() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val x = rig.requests.exchanges[0]
        rig.server.respond(x, ok, ScriptedContent(listOf("hi")))
        assertFailsWith<AlreadyAnswered> { rig.server.respond(x, ok, ScriptedContent(listOf("hi"))) }
        rig.h.flush()
        assertFailsWith<AlreadyAnswered> { rig.server.respond(x, ok, ScriptedContent(listOf("hi"))) }
        assertFailsWith<UnknownExchange> { rig.server.respond(H1Exchange(5), ok, ScriptedContent(listOf("hi"))) }
        assertFailsWith<NotAFinalStatus> {
            rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
            rig.server.respond(rig.requests.exchanges[1], responseHead(Status.EarlyHints), MessageContent.None)
        }
        rig.h.lose()
        assertEquals(Answered.Closed, rig.server.respond(rig.requests.exchanges[1], ok, ScriptedContent(listOf("hi"))))
        assertIs<End.Lost>(rig.requests.ends.last())
    }

    @Test
    fun closeFinishesOnceTheRequestsReadAreAnswered() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.server.close()
        rig.h.flush()
        assertEquals("", rig.h.writtenHex(), "the request read is still answered")
        rig.server.respond(rig.requests.exchanges[0], ok, ScriptedContent(listOf("hi")))
        rig.h.flush()
        assertEquals("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\nhi|Finished|", hexToText(rig.h.writtenHex()))
        val idle = ServerRig()
        idle.server.close()
        idle.h.flush()
        assertEquals("|Finished|", idle.h.writtenHex())
    }

    @Test
    fun requestsPastTheInFlightBoundAreNotReadAndTheConnectionClosesAfterTheOnesRead() {
        val rig = ServerRig(H1ServerSettings.Default.withMaxInFlight(2))
        rig.h.feed("GET /1 HTTP/1.1\r\nHost: h\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\nGET /3 HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(2, rig.requests.exchanges.size)
        for (x in rig.requests.exchanges) rig.server.respond(x, ok, ScriptedContent(listOf("hi")))
        rig.h.flush()
        val r = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n"
        assertEquals("$r\r\nhi${r}connection: close\r\n\r\nhi|Finished|", hexToText(rig.h.writtenHex()))
        assertFailsWith<com.ditchoom.sansio.LimitOutOfRange> { H1ServerSettings.Default.withMaxInFlight(0) }
    }

    @Test
    fun responseContentIsHeldToItsLength() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.server.respond(rig.requests.exchanges[0], ok, ScriptedContent(listOf("abc")))
        assertFailsWith<ContentLengthMismatch> { rig.h.flush() }
        val rig2 = ServerRig()
        rig2.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        assertFailsWith<ContentFramingMismatch> {
            rig2.server.respond(rig2.requests.exchanges[0], ok, MessageContent.None)
        }
        assertFailsWith<FramingConflict> {
            rig2.server.respond(
                rig2.requests.exchanges[0],
                responseHead(Status.Ok, "Content-Length" to "1", "Transfer-Encoding" to "chunked"),
                ScriptedContent(listOf("a")),
            )
        }
        assertFailsWith<NotHttp1> {
            rig2.server.respond(rig2.requests.exchanges[0], responseHead(Status.Ok, version = HttpVersion.Http2), MessageContent.None)
        }
    }

    @Test
    fun responseContentSurvivesAStarvedOutletWithoutLosingAByte() {
        val rig = ServerRig()
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        val body = ScriptedContent(listOf("Wiki", "pedia", "in", "chunks."))
        rig.server.respond(rig.requests.exchanges[0], responseHead(Status.Ok), body)
        rig.h.room(0)
        rig.h.room("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n".length)
        val got = StringBuilder(rig.h.written())
        var room = 0
        while (!body.finished && room < 400) {
            rig.h.room(++room % 9)
            got.append(rig.h.written())
        }
        assertEquals(
            "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n2\r\nin\r\n7\r\nchunks.\r\n0\r\n\r\n",
            got.toString(),
        )
    }

    @Test
    fun thePeerFinishingInsideARequestIsATruncationWithCountsAndAborts() {
        for ((bytes, expect) in listOf(
            "GET / HT" to "${End.Truncated(H1Frame.Head, 9, 8)}",
            "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\nabc" to
                "${End.Truncated(H1Frame.Content, 58, 51)}",
            "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nab" to
                "${End.Truncated(H1Frame.Chunked, 62, 61)}",
        )) {
            val out = runServerCase(bytes, intArrayOf(bytes.length), answer = { _, _, _ -> })
            assertTrue(out.contains("end($expect);\n"), "$bytes\n$out")
        }
        val extraLine = "GET / HTTP/1.1\r\nHost: h\r\n\r\n\r\n"
        val blank = runServerCase(extraLine, intArrayOf(extraLine.length))
        assertTrue(blank.contains("end(Failure/End/ByPeer/PeerFinished);\n"), blank)
    }

    @Test
    fun anAnswerThatClosesStopsReadingAtOnceWhateverTheSplit() {
        // Found by ServerFuzzTest: a close-delimited answer to HTTP/1.0, then bytes that are no request. Whether those
        // bytes were read (and refused) depended on whether they came before the flush; now reading stops at the answer.
        val out =
            assertServerSameAtEverySplit(
                "close-delimited",
                "POST / HTTP/1.0\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nokHEADa/ HTTP/1.0\r\n\r\n",
                answer = fuzzAnswer(1),
            )
        assertTrue(out.contains("end(Failure/End/ByPeer/PeerFinished"), out)
    }

    @Test
    fun contentAnsweredBeforeItsContinueIsNotReadWhateverTheSplit() {
        // Found by ServerFuzzTest: a final answer before 100 Continue, the content already sent anyway. It is dropped
        // (the client may never send it), so no split decides whether it was read.
        val out =
            assertServerSameAtEverySplit(
                "expect answered early",
                "PUT / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\nzz\r\n",
                answer = fuzzAnswer(0),
            )
        assertTrue(out.contains("content 0 Failure/End/ByUs/WeFinished"), out)
        assertTrue(out.contains("connection: close"), out)
    }

    /** Content that offers [piece] once and throws [bug] when asked again. */
    private class ThrowsAfterOnePiece(
        piece: String,
        private val bug: Throwable,
    ) : MessageContent {
        private val body = ConstantBody(wire(piece))
        private var offered = false

        override fun writeTo(out: ContentOutlet) {
            if (offered) throw bug
            val segments = body.segments()
            if (out.piece(segments) == Put.Taken) offered = true else segments.close()
        }
    }
}

/** Renders [hex] from `writtenHex` as text, cuts shown as `|Mark|` (a link's `|None|` dropped). */
fun hexToText(hex: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < hex.length) {
        if (hex[i] == '|') {
            val end = hex.indexOf('|', i + 1)
            if (hex.substring(i, end + 1) != "|None|") out.append(hex, i, end + 1)
            i = end + 1
        } else {
            out.append(hex.substring(i, i + 2).toInt(16).toChar())
            i += 2
        }
    }
    return out.toString()
}
