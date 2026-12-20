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
 * When an HTTP/1.1 client connection is kept for the next request and when it ends (RFC 9112 section 9, persistence):
 *
 * - one exchange at a time: a second request while one is in flight answers [Begun.Busy], and the connection is reused after a
 *   response read to its framing end;
 * - `Connection: close`, said by either side, ends our direction after the exchange and takes no more requests;
 * - a response read until the peer closes ends in order when the peer finishes, and the connection takes no other request, whatever
 *   its fields say of persistence.
 *
 * An engine subclasses it once with a [Http1ClientFactory].
 */
abstract class Http1KeepAliveContract(
    private val clients: Http1ClientFactory,
) {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = clients.create(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedEngine(client, log))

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
        val c2 = clients.create(H1Settings.Default)
        val h2 = MachineHarness(LoggedEngine(c2, log2))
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

    @Test
    fun aConnectionReadUntilCloseTakesNoOtherRequestWhenItsExchangeEnds() {
        for (persistence in listOf("", "Connection: keep-alive\r\n")) {
            val c = clients.create(H1Settings.Default)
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
}
