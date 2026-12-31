@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h1

import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.testkit.client.ContentEnd
import com.ditchoom.http.testkit.client.GatedContent
import com.ditchoom.http.testkit.client.TrackedPieces
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What HTTP/1.1 alone decides about an error answer that comes while request content is going out (RFC 9112 §9.5, §9.6). */
class EarlyAnswerTest {
    private val answer = "HTTP/1.1 413 X\r\ncontent-length: 4\r\n\r\nno!!"

    @Test
    fun chunkedContentThatWasNotEndedIsStoppedAndTheConnectionClosesOnceTheAnswerIsRead() {
        val tracked = TrackedPieces()
        val content = GatedContent(listOf("aaaa", "bbbb"), tracked, released = 1)
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(requestHead(Method.Post, "/up", "host" to "h", "transfer-encoding" to "chunked"), content, LoggedResponse(EventLog()))
        val h = MachineHarness(client)
        h.room(4096)
        h.written()
        content.releaseAll()
        h.feed(wire(answer.substring(0, 38)))
        assertEquals("", h.written(), "the content that was ready is not written once the answer is an error")
        assertEquals(Begun.Busy, client.readiness(), "the answer is still being read")
        h.feed(wire(answer.substring(38)))
        val hex = h.writtenHex()
        assertTrue(hex.contains("|Finished|"), "closed once the answer was whole: $hex")
        assertTrue(content.end == ContentEnd.Open, "no last chunk: the framing stays incomplete, so the connection cannot be reused")
        assertEquals(Begun.Closed, client.readiness())
        assertEquals(0, tracked.out + tracked.freedTwice)
    }

    @Test
    fun aRequestWaitingForTheContinueIsStoppedByAnErrorAnswerAndSendsNoContent() {
        val tracked = TrackedPieces()
        val content = GatedContent(listOf("aaaa"), tracked)
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(
            requestHead(Method.Post, "/up", "host" to "h", "content-length" to "4", "expect" to "100-continue"),
            content,
            LoggedResponse(EventLog()),
        )
        val h = MachineHarness(client)
        h.room(4096)
        h.written()
        h.feed(wire(answer))
        val hex = h.writtenHex()
        assertTrue(hex.contains("|Finished|"), hex)
        assertTrue(content.end == ContentEnd.Open)
        assertEquals(Begun.Closed, client.readiness())
        assertEquals(0, tracked.out + tracked.freedTwice)
    }

    @Test
    fun contentWhoseEveryByteIsAlreadyOutHasNothingLeftToStopAndTheConnectionIsReused() {
        val client = H1Client(H1Settings.Default, testMemory)
        // Every declared byte is offered; only the end of the content has not been taken yet.
        val tracked = TrackedPieces()
        var offered = false
        val bytesOnly =
            MessageContent { out: ContentOutlet ->
                if (!offered) {
                    offered = true
                    out.piece(tracked.segments("aaaa"))
                }
            }
        client.send(requestHead(Method.Post, "/up", "host" to "h", "content-length" to "4"), bytesOnly, LoggedResponse(EventLog()))
        val h = MachineHarness(client)
        h.room(4096)
        h.written()
        h.feed(wire(answer))
        assertEquals(Begun.Started, client.readiness(), "all four declared bytes are in the output: the framing is complete")
        assertTrue(!h.writtenHex().contains("|Finished|"))
        assertEquals(0, tracked.out + tracked.freedTwice)
    }

    // RFC 9110 §10.1.1: the client waits for a 100 "if the method, target URI, and header fields are not sufficient to cause an
    // immediate success, redirect, or error response". A final response in its place is that immediate answer: no 100 will
    // follow, nothing asks for the content, and the wait is over, as every other client reads it. The content is not sent (RFC 9112
    // §9.5: cease transmitting), and the request's framing stays incomplete, so the connection closes after the response (§9.6).
    private fun aFinalAnswerInPlaceOfTheContinue(status: String) {
        val tracked = TrackedPieces()
        val content = GatedContent(listOf("da", "ta"), tracked)
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(
            requestHead(Method.Put, "/up", "host" to "h", "content-length" to "4", "expect" to "100-continue"),
            content,
            LoggedResponse(EventLog()),
        )
        val h = MachineHarness(client)
        h.room(4096)
        h.written()
        h.feed(wire("HTTP/1.1 $status\r\ncontent-length: 4\r\n\r\nno"))
        // The wait's time passes with the response still arriving: a wait that had only been ended by the clock would send now.
        h.advance(H1Settings.Default.continueWait.inWholeNanoseconds + 1)
        assertEquals("", h.written(), "the answer ended the wait, and nothing of the content went out")
        h.feed(wire("!!"))
        assertTrue(h.writtenHex().contains("|Finished|"), "closed once the answer was whole")
        assertTrue(content.end == ContentEnd.Open)
        assertEquals(Begun.Closed, client.readiness())
        assertEquals(0, tracked.out + tracked.freedTwice)
    }

    @Test
    fun aSuccessAnswerInPlaceOfTheContinueEndsTheWaitAndSendsNoContent() = aFinalAnswerInPlaceOfTheContinue("200 OK")

    @Test
    fun aRedirectInPlaceOfTheContinueEndsTheWaitAndSendsNoContent() = aFinalAnswerInPlaceOfTheContinue("307 Temporary Redirect")

    @Test
    fun anErrorAnswerInPlaceOfTheContinueEndsTheWaitAndSendsNoContent() = aFinalAnswerInPlaceOfTheContinue("417 Expectation Failed")
}
