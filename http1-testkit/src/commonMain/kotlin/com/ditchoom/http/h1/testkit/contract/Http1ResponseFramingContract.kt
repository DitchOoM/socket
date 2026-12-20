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
 * How an HTTP/1.1 client frames the response it reads (RFC 9112 section 6.3, the smuggling rules of section 11.2):
 *
 * - a response to HEAD, a 204 and a 304 carry no content whatever their fields say, and leave the connection reusable;
 * - a response byte before the request went out, one after the response ended (a second answer smuggled behind the first), and a
 *   switch nobody asked for are violations that end the connection.
 *
 * An engine subclasses it once with a [Http1ClientFactory].
 */
abstract class Http1ResponseFramingContract(
    private val clients: Http1ClientFactory,
) {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = clients.create(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedEngine(client, log))

    private fun get(target: String = "/") = requestHead(Method.Get, target, "Host" to "h")

    @Test
    fun headAnd204And304CarryNoContentWhateverTheirFields() {
        for ((method, response) in listOf(
            Method.Head to "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\n",
            Method.Get to "HTTP/1.1 204 No Content\r\nContent-Length: 50\r\n\r\n",
            Method.Get to "HTTP/1.1 304 Not Modified\r\nTransfer-Encoding: chunked\r\n\r\n",
        )) {
            val l = EventLog()
            val c = clients.create(H1Settings.Default)
            val hh = MachineHarness(LoggedEngine(c, l))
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
}
