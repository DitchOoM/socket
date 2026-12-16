package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestContent
import com.ditchoom.http.ResponseEvents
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

/** The client connection's behaviour, exchange by exchange, on the scripted link. */
class ClientTest {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = H1Client(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedClient(client, log))

    private fun get(target: String = "/") = requestHead(Method.Get, target, "Host" to "h")

    @Test
    fun aGetIsWrittenAndItsResponseReadWithTheConnectionKept() {
        assertEquals(Begun.Started, client.send(get("/a"), RequestContent.None, events))
        assertEquals(Begun.Busy, client.send(get("/b"), RequestContent.None, events))
        h.room(Int.MAX_VALUE)
        assertEquals("GET /a HTTP/1.1\r\nhost: h\r\n\r\n", h.written())
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi")
        assertEquals(
            "head 200 [content-length=2] Framing.length(2);message(6869);exchange PeerFinished Failure/End/ByPeer/PeerFinished trailers=;",
            log.transcript(),
        )
        assertEquals(Begun.Started, client.send(get("/b"), RequestContent.None, events), "the connection is reused")
        h.flush()
        assertEquals("GET /b HTTP/1.1\r\nhost: h\r\n\r\n", h.written())
    }

    @Test
    fun connectionCloseOnEitherSideClosesAfterTheExchange() {
        client.send(requestHead(Method.Get, "/", "Host" to "h", "Connection" to "close"), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        h.discardOutput()
        h.feed("HTTP/1.1 204 No Content\r\n\r\n")
        assertEquals("|Finished|", h.writtenHex(), "our FIN after the exchange")
        assertEquals(Begun.Closed, client.send(get(), RequestContent.None, events))

        val log2 = EventLog()
        val c2 = H1Client(H1Settings.Default)
        val h2 = MachineHarness(LoggedClient(c2, log2))
        c2.send(get(), RequestContent.None, LoggedResponse(log2))
        h2.room(Int.MAX_VALUE)
        h2.discardOutput()
        h2.feed("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        assertEquals("|Finished|", h2.writtenHex())
    }

    @Test
    fun aResponseReadUntilCloseEndsInOrderWhenThePeerFinishes() {
        client.send(get(), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 200 OK\r\n\r\nall of it")
        h.finish()
        assertTrue(h.isEnded)
        assertEquals(
            "head 200  Framing.UntilClose;message(616c6c206f66206974);" +
                "exchange PeerFinished Failure/End/ByPeer/PeerFinished trailers=;" +
                "end(Failure/End/ByPeer/PeerFinished);",
            log.transcript(),
        )
    }

    /** What ended such content is the server's finish, whatever its fields say of persistence: it is never reused. */
    @Test
    fun aConnectionReadUntilCloseTakesNoOtherRequestWhenItsExchangeEnds() {
        for (persistence in listOf("", "Connection: keep-alive\r\n")) {
            val c = H1Client(H1Settings.Default)
            val harness = MachineHarness(c)
            val ready = ArrayList<Begun>()
            val to = LoggedResponse(EventLog())
            val watching =
                object : ResponseEvents<ReceivedResponse> by to {
                    override fun ended(
                        end: End,
                        trailers: Fields,
                    ) {
                        ready += c.readiness()
                        to.ended(end, trailers)
                    }
                }
            c.send(get(), RequestContent.None, watching)
            harness.room(Int.MAX_VALUE)
            harness.feed("HTTP/1.1 200 OK\r\n$persistence\r\nall of it")
            harness.finish()
            assertEquals(listOf(Begun.Closed), ready, persistence)
        }
    }

    @Test
    fun headAnd204And304CarryNoContentWhateverTheirFields() {
        for ((method, response) in listOf(
            Method.Head to "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\n",
            Method.Get to "HTTP/1.1 204 No Content\r\nContent-Length: 50\r\n\r\n",
            Method.Get to "HTTP/1.1 304 Not Modified\r\nTransfer-Encoding: chunked\r\n\r\n",
        )) {
            val l = EventLog()
            val c = H1Client(H1Settings.Default)
            val hh = MachineHarness(LoggedClient(c, l))
            c.send(requestHead(method, "/", "Host" to "h"), RequestContent.None, LoggedResponse(l))
            hh.room(Int.MAX_VALUE)
            hh.feed(response)
            assertTrue(
                l.transcript().contains("exchange PeerFinished Failure/End/ByPeer/PeerFinished"),
                "$method $response: ${l.transcript()}",
            )
            assertEquals(
                Begun.Started,
                c.send(get(), RequestContent.None, LoggedResponse(l)),
                "$method $response leaves the connection reusable",
            )
        }
    }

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
        val c = H1Client(H1Settings.Default)
        c.send(
            requestHead(Method.Post, "/", "Host" to "h", "Content-Length" to "5"),
            ScriptedContent(listOf("ab")),
            LoggedResponse(EventLog()),
        )
        assertFailsWith<ContentLengthMismatch> { MachineHarness(c).room(Int.MAX_VALUE) }
        val t = FieldList(BufferFactory.managed()).also { it.add(FieldName("x"), "1") }
        val c2 = H1Client(H1Settings.Default)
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

    @Test
    fun anUpgradeHandsEveryLaterByteToTheMachineAbove() {
        val above = RecordingMachine(log)
        val head = requestHead(Method.Get, "/chat", "Host" to "h", "Connection" to "Upgrade", "Upgrade" to "websocket")
        assertEquals(Begun.Started, client.upgrade(head, RequestContent.None, events, above))
        h.room(Int.MAX_VALUE)
        h.discardOutput()
        h.feed("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\nframe")
        h.feed("more")
        h.lose()
        assertEquals(
            "head 101 [upgrade=websocket][connection=Upgrade] Framing.Switched;" +
                "message();exchange PeerFinished Failure/End/ByPeer/PeerFinished trailers=;" +
                "above opened;message(6672616d656d6f7265);above ended Failure/End/Broke/Lost(why=Other);" +
                "end(Failure/End/Broke/Lost(why=Other));",
            log.transcript(),
        )
    }

    @Test
    fun aRefusedUpgradeIsAnOrdinaryExchangeAndTheMachineAboveIsNeverCalled() {
        val above = RecordingMachine(log)
        client.upgrade(requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket"), RequestContent.None, events, above)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 426 Upgrade Required\r\nContent-Length: 2\r\n\r\nno")
        assertEquals(0, above.opened)
        assertEquals(Begun.Started, client.send(get(), RequestContent.None, events))
    }

    @Test
    fun aConnectTunnelSwitchesOn2xx() {
        val above = RecordingMachine(log)
        client.upgrade(requestHead(Method.Connect, "example.org:443", "Host" to "example.org:443"), RequestContent.None, events, above)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 200 Connection Established\r\n\r\n\u0016\u0003\u0001")
        h.lose()
        assertTrue(log.transcript().contains("above opened;message(160301);"), log.transcript())
    }

    @Test
    fun aResponseByteBeforeTheRequestWentOutIsRefused() {
        client.send(get(), RequestContent.None, events)
        h.room(0)
        h.feed("HTTP/1.1 200 OK\r\n\r\n")
        assertViolation(H1Violation.Response.UnexpectedResponse)
    }

    @Test
    fun aByteAfterTheResponseIsNeverTheNextRequestsAnswer() {
        client.send(get(), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        // A server (or a smuggled body) answering twice: the second answer must not wait for our next request.
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nokHTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nevil")
        assertViolation(H1Violation.Response.UnexpectedResponse, exchangeEnded = 1)
        assertEquals(Begun.Closed, client.send(get(), RequestContent.None, events))
    }

    @Test
    fun aSwitchNobodyAskedForIsRefused() {
        client.send(get(), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\n\r\n")
        assertViolation(H1Violation.Response.UnrequestedSwitch)
    }

    @Test
    fun theConnectionClosingBeforeAnyResponseByteSaysNothingWasRead() {
        client.send(get(), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        h.finish()
        val cut = assertIs<End.Truncated>(lastExchangeEnd())
        assertEquals(0, cut.receivedBytes)
        assertEquals(H1Frame.Head, cut.at)
        assertIs<End.PeerFinished>(log.lastEnd, "the connection itself ended in order")
    }

    @Test
    fun aLengthBodyCutShortCountsWhatArrived() {
        client.send(get(), RequestContent.None, events)
        h.room(Int.MAX_VALUE)
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc")
        h.finish()
        val cut = assertIs<End.Truncated>(log.lastEnd)
        assertEquals(H1Frame.Content, cut.at)
        assertEquals(39L + 10, cut.expectedBytes)
        assertEquals(39L + 3, cut.receivedBytes)
        h.assertNothingKept()
    }

    private fun lastExchangeEnd(): End = events.endList.last()

    private fun assertViolation(
        code: H1Violation,
        exchangeEnded: Int = 1,
    ) {
        assertTrue(h.hasRefused, "refused")
        h.flush()
        assertTrue(h.isEnded, "the connection ended")
        val end = log.lastEnd
        assertEquals<Any>(code, end)
        assertEquals(exchangeEnded, events.ends)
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
