package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.h3.H3Code
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3BodyWriter
import com.ditchoom.http.h3.Http3DataPiece
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.http.h3.asFailure
import com.ditchoom.http.h3.requestAnswered
import com.ditchoom.http.interimNotSent
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import kotlin.time.Duration

/**
 * The response side of one request stream (RFC 9114 §4.1), under the shared lane's exchange ([H3ServerExchange]). Answer in one call,
 * [send], or stream: [sendHeaders] (the `:status` pseudo-header is added automatically), then zero or more [writeBody] DATA frames,
 * then [finish], which ends the response and may carry trailers. The [Responded] a call of [send], [finish] or [reset] gives is what the
 * handler returns, and only those create one.
 */
internal class Http3ServerResponse(
    private val stream: H3Stream,
    // Encodes a field section through the server's QPACK (dynamic when capacity > 0, else static).
    private val encodeSection: suspend (head: List<QpackHeaderField>, fields: Fields) -> SectionToSend,
) {
    /** What the bounds of its writes are counted on: the clock of the connection's config. */
    @OptIn(ExperimentalSansIoApi::class)
    val clock: Clock get() = stream.clock

    private val body = Http3BodyWriter(stream)

    private var headersSent = false

    @PublishedApi internal var answer: Answer = Answer.Open
    private var bodyBytes = 0L

    /** Send the response HEADERS frame: `:status` first (RFC 9114 §4.3.1), then [headers]. Once only. */
    suspend fun sendHeaders(
        status: Status,
        headers: Fields = Fields.Empty,
    ) = sendHeaders(status, headers, SendEnd.More)

    private suspend fun sendHeaders(
        status: Status,
        headers: Fields,
        end: SendEnd,
    ) {
        check(!headersSent) { "response HEADERS already sent" }
        check(answer === Answer.Open) { "response already finished" }
        encodeSection(listOf(QpackHeaderField(":status", status.code.toString())), headers).sendOn(stream, end)
        headersSent = true
        stream.flightSent()
        stream.watch.requestAnswered(H3Role.Server, stream, status.code)
    }

    /**
     * Send [chunk]'s remaining bytes as response-body DATA frames. Call [sendHeaders] first. [chunk] is read in place and
     * stays the caller's; its position moves past the frames that went. It waits for the peer no longer than [wait].
     */
    suspend fun writeBody(
        chunk: ReadBuffer,
        wait: Duration,
    ) {
        mayWrite()
        // Counted before the write, so the write stays the last call: a tail call needs no continuation, which is what keeps
        // the body path allocation-free. A write that failed leaves the count as the bytes this response handed to its stream.
        bodyBytes += chunk.remaining()
        body.write(chunk, wait)
    }

    /** [writeBody] of all [chunks] as one write. */
    suspend fun writeBody(
        chunks: List<ReadBuffer>,
        wait: Duration,
    ) {
        mayWrite()
        for (i in chunks.indices) bodyBytes += chunks[i].remaining()
        body.write(chunks, wait)
    }

    private fun mayWrite() {
        check(headersSent) { "call sendHeaders before writeBody" }
        check(answer === Answer.Open) { "response already finished" }
    }

    /**
     * Ends a streamed response (RFC 9114 §4.1): [trailers] as a trailing field section when there are any, then the stream's
     * FIN. Call [sendHeaders] first. A QUIC connection that ended under it is the [Responded.SentNoAck] it left, not an exception.
     */
    suspend fun finish(trailers: Fields = Fields.Empty): Responded {
        check(headersSent) { "call sendHeaders before finish" }
        return body.finishing {
            answering {
                body.ifEnded { return@answering }
                if (trailers.size > 0) encodeSection(emptyList(), trailers).sendOn(stream, SendEnd.More)
                stream.finish()
            }
        }
    }

    /** Head only: HEADERS (`:status` + [headers]) and the stream's FIN, for a 204, a 304 or an answer to HEAD. */
    suspend fun send(
        status: Status,
        headers: Fields = Fields.Empty,
    ): Responded = answering { sendHeaders(status, headers, SendEnd.Finish) }

    /** One shot: HEADERS (`:status` + [headers]), then [content] as DATA frames and the FIN. [content] is read in place and stays the caller's. */
    suspend fun send(
        status: Status,
        headers: Fields,
        content: ReadBuffer,
    ): Responded =
        answering {
            if (content.remaining() == 0) {
                sendHeaders(status, headers, SendEnd.Finish)
            } else {
                sendHeaders(status, headers, SendEnd.More)
                val size = content.remaining()
                Http3StreamWriter.writeBody(stream, content, Http3DataPiece(), SendEnd.Finish, stream.writePolicy)
                bodyBytes += size
            }
        }

    /**
     * Answers with no response: the stream's sending side is reset with [code] ([Http3ErrorCode], e.g. `REQUEST_REJECTED`, which
     * tells the client the request was not processed and is safe to send again). The request's receiving side is stopped with it.
     */
    suspend fun reset(code: Long): Responded {
        val prior = answer
        if (prior is Answer.Done) return Responded.AlreadyAnswered(prior.responded)
        stream.reset(code, ResetWhy.ByApplication)
        return Responded.Reset(RawCode(code)).also { answer = Answer.Done(it) }
    }

    /**
     * An interim head (RFC 9114 §4.1): HEADERS with a 1xx `:status` before the final one, which is not [Status] 101 (a switch of protocols is
     * not an interim answer in HTTP/3). Answers why it was not written: [StatusNotAllowedHere] for a status that is not interim, and for any once the
     * response began; the end of a stream that is over.
     */
    suspend fun interim(
        status: Status,
        fields: Fields,
    ): Outcome<Unit, InterimNotSent> {
        if (status.code !in 100..199 || status.code == 101) return Outcome.failed(StatusNotAllowedHere(status))
        // No interim head comes after the final one: the caller's mistake, whatever became of the stream since.
        if (headersSent) return Outcome.failed(StatusNotAllowedHere(status))
        val prior = answer
        if (prior is Answer.Done) return Outcome.failed(prior.responded.whyOver(status))
        return try {
            encodeSection(listOf(QpackHeaderField(":status", status.code.toString())), fields).sendOn(stream, SendEnd.More)
            Outcome.Ok
        } catch (e: Http3TransportException) {
            Outcome.failed(interimNotSent(e.asFailure()))
        }
    }

    // Why nothing more goes out after this, which sent no head.
    private fun Responded.whyOver(asked: Status): InterimNotSent =
        when (this) {
            is Responded.Reset -> InterimNotSent.Ended(End.WeReset(code))
            is Responded.NotSent -> interimNotSent(why)
            else -> StatusNotAllowedHere(asked)
        }

    /** [open] when no response was begun or ended; otherwise a second answer is [Responded.AlreadyAnswered], never a throw. */
    inline fun answeredOr(open: () -> Responded): Responded {
        val prior = answer
        return if (prior is Answer.Done) Responded.AlreadyAnswered(prior.responded) else open()
    }

    /** Runs [then] with how the response came out, when it is over. */
    inline fun ifOver(then: (Responded) -> Unit) {
        val prior = answer
        if (prior is Answer.Done) then(prior.responded)
    }

    // Runs [write], the writes of an answer; one that fails because the QUIC stream or connection ended is the answer's typed end.
    // A second answer writes nothing and is the [Responded.AlreadyAnswered] holding the first, however that one ended.
    private suspend inline fun answering(write: () -> Unit): Responded {
        val prior = answer
        if (prior is Answer.Done) return Responded.AlreadyAnswered(prior.responded)
        val responded =
            try {
                write()
                whatWasSent()
            } catch (e: Http3TransportException) {
                // What stopped a write of the answer may have left the stream open, which would then end clean after a part.
                if (e.failure !is Http3TransportFailure.Gone.ConnectionEnded) {
                    stream.resetSending(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                }
                if (headersSent) Responded.SentNoAck(e.asFailure(), bodyBytes.bytes) else Responded.NotSent(e.asFailure())
            }
        answer = Answer.Done(responded)
        return responded
    }

    /**
     * Ends a streamed response that lost some of its content to [why]: a clean end would vouch for the rest, so there is none, and the peer
     * reads a reset.
     */
    fun endUnfinished(why: Failure): Responded {
        val prior = answer
        if (prior is Answer.Done) return Responded.AlreadyAnswered(prior.responded)
        stream.resetSending(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
        body.ifEnded { if (it is Http3BodyWriter.EndOfBody.StoppedByPeer) return whatWasSent().also { sent -> answer = Answer.Done(sent) } }
        return Responded.SentNoAck(why, bodyBytes.bytes).also { answer = Answer.Done(it) }
    }

    /** How [responded], the end of this response, is told to who closes or writes it: a reset is the peer's or our own. */
    fun endOf(responded: Responded): Outcome<Unit, TransferFailed> {
        body.ifEnded {
            if (it is Http3BodyWriter.EndOfBody.StoppedByPeer) {
                return Outcome.failed(End.PeerReset(H3Code.decode(it.code.value)))
            }
        }
        return responded.ended()
    }

    private fun whatWasSent(): Responded {
        body.ifEnded {
            return when (it) {
                Http3BodyWriter.EndOfBody.Cut -> Responded.Reset(RawCode(Http3ErrorCode.REQUEST_CANCELLED))
                is Http3BodyWriter.EndOfBody.StoppedByPeer -> Responded.Reset(H3Code.decode(it.code.value))
            }
        }
        return Responded.Sent(bodyBytes.bytes)
    }

    /** FIN the send side if the handler's answer has not (it reset, or a streamed response was ended by the handler's return). Idempotent. */
    internal suspend fun close() {
        if (answer is Answer.Done) return
        body.finishing { answering { stream.finish() } }
    }

    @PublishedApi internal sealed interface Answer {
        object Open : Answer

        class Done(
            val responded: Responded,
        ) : Answer
    }
}
