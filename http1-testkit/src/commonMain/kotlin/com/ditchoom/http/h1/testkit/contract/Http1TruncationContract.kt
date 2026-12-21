package com.ditchoom.http.h1.testkit.contract

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.H1Frame
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.testkit.Http1ClientFactory
import com.ditchoom.http.h1.testkit.LoggedEngine
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a client connection says when the peer cuts it short (RFC 9112 section 8): the end of the exchange is [End.Truncated] with
 * where it was cut ([com.ditchoom.http.h1.H1Frame]) and how many bytes of how many arrived, and the connection's own end is still
 * the peer's orderly finish. Nothing is held when it is over.
 *
 * An engine subclasses it once with a [Http1ClientFactory].
 */
abstract class Http1TruncationContract(
    private val clients: Http1ClientFactory,
) {
    private val log = EventLog()
    private val events = LoggedResponse(log)
    private val client = clients.create(H1Settings.Default.withContinueWait(500.milliseconds))
    private val h = MachineHarness(LoggedEngine(client, log))

    private fun get(target: String = "/") = requestHead(Method.Get, target, "Host" to "h")

    @Test
    fun theConnectionClosingBeforeAnyResponseByteSaysNothingWasRead() {
        client.send(get(), MessageContent.None, events)
        h.room(Int.MAX_VALUE)
        h.finish()
        val cut = assertIs<End.Truncated>(lastExchangeEnd())
        assertEquals(0, cut.receivedBytes)
        assertEquals(H1Frame.Head, cut.at)
        assertIs<End.PeerFinished>(log.lastEnd, "the connection itself ended in order")
    }

    @Test
    fun aLengthBodyCutShortCountsWhatArrived() {
        client.send(get(), MessageContent.None, events)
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
}
