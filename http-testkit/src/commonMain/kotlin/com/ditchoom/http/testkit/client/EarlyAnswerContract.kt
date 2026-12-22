package com.ditchoom.http.testkit.client

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** When the server's answer reaches a client that is still sending request content. */
public enum class AnswerAt {
    /** While a write waits: the transport has room for the first piece only, and the answer comes before it opens more. */
    WhileAWriteWaits,

    /** In the same turn as the last piece: the client has room, and the answer is read before it frames the last piece. */
    WithTheLastPiece,

    /** After the last piece and the end of the content are on the wire. */
    AfterTheLastPiece,
}

/** What the server does once it has sent its answer. */
public enum class AfterAnswer {
    Nothing,

    /** It asks the client to stop sending: RST_STREAM(NO_ERROR) in HTTP/2, STOP_SENDING(`H3_NO_ERROR`) in HTTP/3, closing the connection in HTTP/1.1. */
    StopsReading,
}

/**
 * One upload against a scripted server: [pieces] of request content, then the server's [status] and [answer] (its body is delivered in
 * two parts, the first with the head, so a row can look at the connection between them), arriving [at] a moment of the upload. With
 * [AfterAnswer.StopsReading] the server's stop arrives in the same turn as the last byte of its answer.
 */
public class EarlyAnswerScript(
    public val status: Int,
    public val answer: String,
    public val at: AnswerAt,
    public val after: AfterAnswer = AfterAnswer.Nothing,
    public val pieces: List<String> = listOf("aaaa", "bbbb", "cccc"),
) {
    override fun toString(): String = "EarlyAnswerScript($status, $at, $after)"
}

/** What the server's side of the exchange saw the client do with it. */
public sealed interface PeerSaw {
    /** The content ended normally: END_STREAM, the FIN, or the last byte of the declared length. */
    public data object Whole : PeerSaw

    /** Only the request's sending side was ended, with no error: RST_STREAM(NO_ERROR), or RESET_STREAM(`H3_NO_ERROR`) on the request stream. */
    public data object StoppedNoError : PeerSaw

    /** The client closed the connection (HTTP/1.1: the request's framing was left incomplete). */
    public data object ClosedConnection : PeerSaw

    /** Nothing ended: the stream and the connection are open. */
    public data object StillOpen : PeerSaw
}

/** What the app's call came to. */
public sealed interface AppHeard {
    @Value
    public class Answered(
        public val answer: Heard.Answer,
    ) : AppHeard

    /** The call gave no answer. */
    public data object Silent : AppHeard
}

/** When the app had the answer. */
public enum class AnsweredWhile { WritesHeld, AfterRoomOpened }

/** Whether the sender's content reached its end. */
public enum class ContentEnd { Open, Finished }

/** What the connection can do after the exchange. */
public enum class ConnectionAfter { CarriesNext, Ended }

/**
 * What the sender of the request content was told when the content stopped. A sans-io machine never asks its sender again
 * ([NotAsked]); a version whose sender calls a write answers it the request's [Told] end. A sender is never [Cancelled]: its scope
 * did not end, and a cancellation there is one user code can swallow.
 */
public sealed interface WriterSaw {
    /** The machine stopped pulling content: there is no write to answer. */
    public data object NotAsked : WriterSaw

    /** Its next write, or the write that was waiting, answered with [end]. */
    @Value
    public class Told(
        public val end: End,
    ) : WriterSaw

    /** A write threw a cancellation. */
    public data object Cancelled : WriterSaw
}

/** What one run of an [EarlyAnswerScript] came to, as the app and the server saw it. */
public class EarlyAnswerRun(
    /** What the app heard: the final status and the whole body, or that the call gave no answer. */
    public val heard: AppHeard,
    /** When the app had the answer: while the writes were still held, or only after the transport's room opened again. */
    public val answeredWhile: AnsweredWhile,
    /** The request content the server received, in order. */
    public val peerGot: String,
    /** Whether the sender's content reached its end (its finish was taken). */
    public val contentEnd: ContentEnd,
    /** What the server saw of the client's end of the request, once the answer was whole. */
    public val peerSaw: PeerSaw,
    /** What the server saw while the answer was only part delivered: a client must read the answer whole before it closes or resets. */
    public val peerSawMidAnswer: PeerSaw,
    /** Whether the connection can carry the next exchange. */
    public val connection: ConnectionAfter,
    /** What the sender of the content was told when it stopped. */
    public val writerSaw: WriterSaw,
    /** Pooled buffers the exchange took and has not given back. */
    public val buffersOut: Int,
)

/** How a client's request content reaches the connection, which decides what the sender of a push-style API is told when the content stops. */
public enum class ContentSender {
    /** The connection pulls the content ([com.ditchoom.http.MessageContent]): no write is ever answered, so there is no sender to tell. */
    Pulled,

    /** The caller writes the content (HTTP/3's `request { write(...) }`): a write after the stop is answered with the end. */
    Pushed,
}

/** A version's client and its scripted server: the part of [EarlyAnswerContract] that is not shared. */
public interface EarlyAnswerRig {
    /** The version under test. */
    public val version: HttpVersion

    /** How the rig's client gets the content: HTTP/3's direct API is written to, every lane pulls. */
    public val sender: ContentSender get() = if (version == HttpVersion.Http3) ContentSender.Pushed else ContentSender.Pulled

    /** Runs [script] on virtual time and says what came of it. */
    public suspend fun run(script: EarlyAnswerScript): EarlyAnswerRun
}

/**
 * What every client does when the server answers while the request content is still going out (owner decision 2026-12-22; RFC 9112
 * §9.5, RFC 9113 §8.1, RFC 9114 §4.1), the same rows in every HTTP version. An error status (4xx, 5xx) is the app's at once and stops
 * the content: HTTP/2 and HTTP/3 end only that request, HTTP/1.1 stops writing and closes the connection once the answer is read.
 * Any other status leaves the exchange full duplex. A version's tests make one with its [EarlyAnswerRig] and call each row from a test
 * of the same name.
 */
public class EarlyAnswerContract(
    private val rig: EarlyAnswerRig,
) {
    private val everything = "aaaabbbbcccc"
    private val http1 = rig.version == HttpVersion.Http11

    // NO_ERROR on the wire: 0x0 in HTTP/2 (RFC 9113 §7), H3_NO_ERROR 0x100 in HTTP/3 (RFC 9114 §8.1).
    private val noError = if (rig.version == HttpVersion.Http3) 0x100L else 0L

    // HTTP/1.1 puts no code on the wire, so there is none to tell.
    private fun assertNoError(
        code: EndCode,
        at: AnswerAt,
    ) = if (http1) assertEquals(EndCode.None, code, "$at") else assertEquals(noError, assertIs<WireCode>(code).wire, "NO_ERROR: $at")

    private fun stoppedBy() = if (http1) PeerSaw.ClosedConnection else PeerSaw.StoppedNoError

    private fun script(
        status: Int,
        at: AnswerAt,
        after: AfterAnswer = AfterAnswer.Nothing,
    ) = EarlyAnswerScript(status, "the answer", at, after)

    private fun EarlyAnswerRun.answer(status: Int): EarlyAnswerRun {
        val heard = assertIs<AppHeard.Answered>(heard, "the app has an answer").answer
        assertEquals(status, heard.status)
        assertEquals("the answer", heard.body, "the answer's body is read whole")
        assertEquals(0, buffersOut, "every pooled buffer went back")
        return this
    }

    public suspend fun anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() {
        val run = rig.run(script(413, AnswerAt.WhileAWriteWaits)).answer(413)
        assertEquals(AnsweredWhile.WritesHeld, run.answeredWhile, "the app had the answer while the write still waited")
        assertEquals("aaaa", run.peerGot, "only what went out before the answer: room opening later sends nothing")
        assertTrue(run.contentEnd == ContentEnd.Open, "the sender never reached the end of its content")
        assertEquals(stoppedBy(), run.peerSaw)
        assertEquals(
            if (http1) ConnectionAfter.Ended else ConnectionAfter.CarriesNext,
            run.connection,
            "HTTP/1.1 closes the connection, HTTP/2 and HTTP/3 end only that request",
        )
    }

    public suspend fun anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() {
        val run = rig.run(script(500, AnswerAt.WithTheLastPiece)).answer(500)
        assertEquals("aaaabbbb", run.peerGot, "the last piece was not framed")
        assertTrue(run.contentEnd == ContentEnd.Open)
        assertEquals(stoppedBy(), run.peerSaw)
        assertEquals(if (http1) ConnectionAfter.Ended else ConnectionAfter.CarriesNext, run.connection)
    }

    public suspend fun anErrorAnswerAfterTheLastPieceChangesNothing() {
        val run = rig.run(script(500, AnswerAt.AfterTheLastPiece)).answer(500)
        assertEquals(everything, run.peerGot)
        assertTrue(run.contentEnd == ContentEnd.Finished)
        assertEquals(PeerSaw.Whole, run.peerSaw)
        assertTrue(run.connection == ConnectionAfter.CarriesNext, "nothing was left to stop: the connection is reused as for any answer")
    }

    public suspend fun aSuccessAnswerWhileAWriteWaitsKeepsSending() {
        val run = rig.run(script(200, AnswerAt.WhileAWriteWaits)).answer(200)
        assertEquals(everything, run.peerGot, "full duplex: the content went on after the head")
        assertTrue(run.contentEnd == ContentEnd.Finished)
        assertEquals(PeerSaw.Whole, run.peerSaw)
        assertTrue(run.connection == ConnectionAfter.CarriesNext)
    }

    public suspend fun aRedirectWhileAWriteWaitsKeepsSendingToo() {
        val run = rig.run(script(307, AnswerAt.WhileAWriteWaits)).answer(307)
        assertEquals(everything, run.peerGot)
        assertTrue(run.contentEnd == ContentEnd.Finished)
        assertTrue(run.connection == ConnectionAfter.CarriesNext)
    }

    public suspend fun theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() {
        val run = rig.run(script(413, AnswerAt.WhileAWriteWaits)).answer(413)
        // HTTP/3 ends only its sending direction, which cuts nothing of the answer: it may go at once. HTTP/1.1 and HTTP/2 end both
        // directions (the connection, RST_STREAM), so they wait for the answer's last byte.
        if (rig.version != HttpVersion.Http3) {
            assertEquals(PeerSaw.StillOpen, run.peerSawMidAnswer, "nothing was closed or reset while the answer was still arriving")
        }
        assertNotEquals(PeerSaw.StillOpen, run.peerSaw, "once it was whole the content was ended")
    }

    public suspend fun aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() {
        val run = rig.run(script(413, AnswerAt.WhileAWriteWaits, AfterAnswer.StopsReading)).answer(413)
        assertEquals("aaaa", run.peerGot)
        assertTrue(run.contentEnd == ContentEnd.Open)
        assertEquals(if (http1) ConnectionAfter.Ended else ConnectionAfter.CarriesNext, run.connection)
    }

    public suspend fun aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() {
        val run = rig.run(script(200, AnswerAt.WhileAWriteWaits, AfterAnswer.StopsReading)).answer(200)
        assertTrue(run.contentEnd == ContentEnd.Open, "the server asked for no more content")
        assertEquals(if (http1) ConnectionAfter.Ended else ConnectionAfter.CarriesNext, run.connection)
    }

    public suspend fun theContentSenderIsToldTheStopAndIsNeverCancelled() {
        for (at in listOf(AnswerAt.WhileAWriteWaits, AnswerAt.WithTheLastPiece)) {
            val run = rig.run(script(413, at)).answer(413)
            when (val saw = run.writerSaw) {
                WriterSaw.NotAsked -> assertEquals(ContentSender.Pulled, rig.sender, "a write is answered: $at")
                is WriterSaw.Told -> {
                    val end = assertIs<End.WeReset>(saw.end, "our stop, as HTTP/2's writer sees it: $at")
                    assertNoError(end.code, at)
                }
                WriterSaw.Cancelled -> throw AssertionError("the sender was cancelled, though its scope did not end: $at")
            }
        }
    }

    public suspend fun aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() {
        val run = rig.run(script(200, AnswerAt.WhileAWriteWaits, AfterAnswer.StopsReading)).answer(200)
        when (val saw = run.writerSaw) {
            WriterSaw.NotAsked -> assertEquals(ContentSender.Pulled, rig.sender)
            is WriterSaw.Told -> {
                val end = assertIs<End.PeerReset>(saw.end, "their stop")
                assertNoError(end.code, AnswerAt.WhileAWriteWaits)
            }
            WriterSaw.Cancelled -> throw AssertionError("the sender was cancelled")
        }
    }
}
