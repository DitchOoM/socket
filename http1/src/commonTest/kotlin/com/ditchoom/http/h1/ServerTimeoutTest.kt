package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Status
import com.ditchoom.http.WaitOutOfRange
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Next
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The server's three waits, on the harness's virtual clock: a slow head, an idle connection, slow request content. */
class ServerTimeoutTest {
    private val settings =
        H1ServerSettings.Default
            .withHeadWait(Deadline.Within(10.seconds))
            .withIdleWait(Deadline.Within(30.seconds))
            .withContentWait(Deadline.Within(5.seconds))
    private val second = 1_000_000_000L

    @Test
    fun aHeadThatDoesNotEndInTimeIsAnswered408AndClosed() {
        val rig = ServerRig(settings)
        rig.h.feed("GET / HTTP/1.1\r\nHo")
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(10 * second)), rig.h.lastNext)
        rig.h.advance(9 * second)
        rig.h.feed("s") // a byte now and then does not move a head's deadline: slowloris is bounded
        rig.h.advance(1 * second)
        assertEquals(
            "HTTP/1.1 408 Request Timeout\r\ncontent-length: 0\r\nconnection: close\r\n\r\n|Finished|",
            hexToText(rig.h.writtenHex()),
        )
        rig.h.finish()
        assertTrue(rig.log.transcript().endsWith("end(${End.Lost(H1Loss.Head)});"), rig.log.transcript())
        assertEquals(0, rig.requests.exchanges.size)
    }

    @Test
    fun anIdleConnectionFinishesInOrderOnceItsWaitPasses() {
        val rig = ServerRig(settings, answerWith("ok"))
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(30 * second)), rig.h.lastNext, "idle from the opening")
        rig.h.advance(20 * second)
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        rig.h.discardOutput()
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(50 * second)), rig.h.lastNext, "idle again from the answer")
        rig.h.advance(29 * second)
        assertEquals("", rig.h.writtenHex())
        rig.h.advance(1 * second)
        assertEquals("|Finished|", rig.h.writtenHex())
        rig.h.finish()
        assertTrue(
            rig.log.transcript().endsWith("end(Failure/End/ByPeer/PeerFinished);"),
            rig.log.transcript(),
        )
    }

    @Test
    fun afterItsEndTheServerAwaitsTheClientsForTheIdleWaitThenResets() {
        val rig = ServerRig(settings, answerWith("ok"))
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n")
        assertTrue(rig.h.writtenHex().endsWith("|Finished|"), "finished after the answer")
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(30 * second)), rig.h.lastNext, "the client's end awaited")
        rig.h.advance(29 * second)
        assertEquals(Next.wakeAt(com.ditchoom.sansio.Nanos(30 * second)), rig.h.lastNext)
        rig.h.advance(1 * second)
        assertTrue(rig.log.transcript().endsWith("end(Failure/End/ByUs/WeReset(code=NONE));"), rig.log.transcript())
    }

    @Test
    fun noIdleDeadlineRunsWhileARequestAwaitsItsAnswer() {
        val rig = ServerRig(settings)
        rig.h.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
        assertEquals(Next.Idle, rig.h.lastNext, "the handler's time is not the client's idleness")
        rig.h.advance(600 * second)
        assertEquals("", rig.h.writtenHex())
    }

    @Test
    fun contentThatStopsArrivingIsAnswered408WhenUnansweredAndClosed() {
        val rig = ServerRig(settings)
        rig.h.feed("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\nab")
        rig.h.advance(4 * second)
        rig.h.feed("cd") // progress moves the deadline
        rig.h.advance(4 * second)
        assertEquals("", rig.h.writtenHex())
        rig.h.advance(1 * second)
        assertEquals(
            "HTTP/1.1 408 Request Timeout\r\ncontent-length: 0\r\nconnection: close\r\n\r\n|Finished|",
            hexToText(rig.h.writtenHex()),
        )
        val deadline = "${End.Lost(H1Loss.Content)}"
        assertTrue(rig.log.transcript().contains("content 0 $deadline"), rig.log.transcript())
        rig.h.finish()
        assertTrue(rig.log.transcript().endsWith("end($deadline);"), rig.log.transcript())
        assertEquals("exchange 0 $deadline;", rig.requests.ended.toString())
    }

    @Test
    fun chunkedContentThatStopsArrivingAfterItsAnswerClosesWithoutA408() {
        val rig =
            ServerRig(settings, { server, _, x ->
                server.respond(x, responseHead(Status.Accepted, "Content-Length" to "0"), MessageContent.None)
            })
        rig.h.feed("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWi")
        assertEquals("HTTP/1.1 202 Accepted\r\ncontent-length: 0\r\n\r\n", rig.h.written())
        rig.h.advance(5 * second)
        assertEquals("|Finished|", rig.h.writtenHex(), "answered already: only the close")
        rig.h.finish()
        assertTrue(rig.log.transcript().endsWith("end(${End.Lost(H1Loss.Chunked)});"), rig.log.transcript())
    }

    @Test
    fun theDefaultsAreThirtySecondsForAHeadAndAMinuteIdleAndForContent() {
        val defaults = H1ServerSettings.Default
        assertEquals(Deadline.Within(30.seconds), defaults.headWait)
        assertEquals(Deadline.Within(60.seconds), defaults.idleWait)
        assertEquals(Deadline.Within(60.seconds), defaults.contentWait)
    }

    @Test
    fun anInfiniteWaitNeverEnds() {
        val rig = ServerRig(settings.withIdleWait(Deadline.UntilClosed).withHeadWait(Deadline.UntilClosed))
        assertEquals(Next.Idle, rig.h.lastNext)
        rig.h.feed("GET / HTTP/1.1\r\nHo")
        assertEquals(Next.Idle, rig.h.lastNext)
        assertFailsWith<WaitOutOfRange> { settings.withHeadWait(Deadline.Within(Duration.ZERO)) }
        assertFailsWith<WaitOutOfRange> { settings.withContentWait(Deadline.Within((-1).seconds)) }
    }

    /** Compile test: a caller's `when` over the categories, and over one category's leaves, needs no `else`. */
    private fun what(v: H1Violation): String =
        when (v) {
            is H1Violation.Line ->
                when (v) {
                    H1Violation.Line.BareLf -> "lf"
                    H1Violation.Line.BareCr -> "cr"
                }
            is H1Violation.StartLine -> "start line"
            is H1Violation.Field -> "field"
            is H1Violation.Host -> "host"
            is H1Violation.Framing -> "framing"
            is H1Violation.Chunk -> "chunk"
            is H1Violation.Response -> "response"
        }

    @Test
    fun aViolationKeepsItsRuleItsStatusAndItsPlaceInTheSpec() {
        val v = H1Violation.Framing.UnsupportedTransferCoding
        assertEquals("framing", what(v))
        assertEquals(Status.NotImplemented, v.status)
        assertEquals(
            "Failure/End/Broke/Violated/Http1/Framing/UnsupportedTransferCoding(code=Not Implemented(0x1f5), " +
                "spec=RFC 9112 section 6.1, at=${H1Frame.Head}, evidence=Evidence(size=0))",
            v.toString(),
        )
        assertEquals(listOf("lf", "cr"), listOf(H1Violation.Line.BareLf, H1Violation.Line.BareCr).map { what(it) })
        assertEquals(violations.size, violations.map { it.path }.toSet().size, "one path a rule")
    }

    @Test
    fun answerForAndTheServerAgree() {
        assertEquals(Status.RequestTimeout, answerFor(End.Lost(H1Loss.Head)))
        assertEquals(Status.UriTooLong, answerFor(End.Overrun(com.ditchoom.http.HttpLimit.RequestLineBytes, 64)))
    }
}
