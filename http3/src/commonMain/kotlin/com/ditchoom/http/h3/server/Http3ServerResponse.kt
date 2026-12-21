package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3DataPiece
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.requestAnswered
import com.ditchoom.http.h3.toQpack
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.Fields

/**
 * The response side of a server [Http3ServerExchange] (RFC 9114 §4.1). Answer in one call, [send], or stream: [sendHeaders]
 * (the `:status` pseudo-header is added automatically), then zero or more [writeBody] DATA frames, then [finish], which
 * ends the response and may carry trailers. The request handler returns the [Responded] a call of [send], [finish] or [reset]
 * gives, and only those create one: a handler that answers nothing does not compile, and nothing answers for it.
 */
class Http3ServerResponse internal constructor(
    private val stream: H3Stream,
    // Encodes a field section through the server's QPACK (dynamic when capacity > 0, else static).
    private val encodeSection: suspend (List<QpackHeaderField>) -> ReadBuffer,
) {
    private val piece = Http3DataPiece()

    private var headersSent = false
    private var finished = false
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
        check(!finished) { "response already finished" }
        val fields =
            buildList {
                add(QpackHeaderField(":status", status.code.toString()))
                addAll(headers.toQpack())
            }
        val section = encodeSection(fields)
        try {
            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(section), end)
        } finally {
            section.freeIfNeeded()
        }
        headersSent = true
        stream.flightSent()
        stream.watch.requestAnswered(H3Role.Server, stream, status.code)
    }

    /**
     * Send [chunk]'s remaining bytes as response-body DATA frames. Call [sendHeaders] first. [chunk] is read in place
     * and never moved; it stays the caller's.
     */
    suspend fun writeBody(chunk: ReadBuffer) {
        check(headersSent) { "call sendHeaders before writeBody" }
        check(!finished) { "response already finished" }
        // Counted before the write, so the write stays the last call: a tail call needs no continuation, which is what keeps
        // the body path allocation-free. A write that failed leaves the count as the bytes this response handed to its stream.
        bodyBytes += chunk.remaining()
        Http3StreamWriter.writeBody(stream, chunk, piece, SendEnd.More)
    }

    /**
     * Ends a streamed response (RFC 9114 §4.1): [trailers] as a trailing field section when there are any, then the stream's
     * FIN. Call [sendHeaders] first. A QUIC connection that ended under it is the [Responded.SentNoAck] it left, not an exception.
     */
    suspend fun finish(trailers: Fields = Fields.Empty): Responded {
        check(headersSent) { "call sendHeaders before finish" }
        check(!finished) { "response already finished" }
        return answering {
            if (trailers.size > 0) {
                val section = encodeSection(trailers.toQpack())
                try {
                    Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(section))
                } finally {
                    section.freeIfNeeded()
                }
            }
            stream.finish()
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
                check(!finished) { "response already finished" }
                val size = content.remaining()
                Http3StreamWriter.writeBody(stream, content, piece, SendEnd.Finish)
                bodyBytes += size
            }
        }

    /**
     * Answers with no response: the stream's sending side is reset with [code] ([Http3ErrorCode], e.g. `REQUEST_REJECTED`, which
     * tells the client the request was not processed and is safe to send again). The request's receiving side is stopped with it.
     */
    suspend fun reset(code: Long): Responded {
        check(!finished) { "response already finished" }
        finished = true
        stream.reset(code, ResetWhy.ByApplication)
        return Responded.Reset(code)
    }

    // Runs [write], the writes of an answer; one that fails because the QUIC stream or connection ended is the answer's typed end.
    private suspend inline fun answering(write: () -> Unit): Responded =
        try {
            write()
            finished = true
            Responded.Sent(bodyBytes.bytes)
        } catch (e: Http3TransportException) {
            finished = true
            if (headersSent) Responded.SentNoAck(End.Threw(e), bodyBytes.bytes) else Responded.NotSent(End.Threw(e))
        }

    /** FIN the send side if the handler's answer has not (it reset, or a streamed response was ended by the handler's return). Idempotent. */
    internal suspend fun close() {
        if (finished) return
        stream.finish()
        finished = true
    }
}

/**
 * What became of a request's answer. A request handler returns one, and only [Http3ServerResponse]'s [send][Http3ServerResponse.send],
 * [finish][Http3ServerResponse.finish] and [reset][Http3ServerResponse.reset] create one (the constructors are internal), so a handler
 * answers, resets or fails typed, and the compiler holds it to that.
 */
sealed interface Responded {
    /** The whole answer was handed to QUIC, the FIN with it: [bytes] of body went out. */
    class Sent internal constructor(
        val bytes: ByteCount,
    ) : Responded {
        override fun toString(): String = "Sent($bytes)"
    }

    /** The answer was no response: the stream was reset with [code]. */
    class Reset internal constructor(
        val code: Long,
    ) : Responded {
        override fun toString(): String = "Reset($code)"
    }

    /** The stream or connection ended before any of the answer left: [why]. */
    class NotSent internal constructor(
        val why: Failure,
    ) : Responded {
        override fun toString(): String = "NotSent($why)"
    }

    /** The stream or connection ended with part of the answer sent, [bytes] of body: [why]. The client does not read the part as the whole. */
    class SentNoAck internal constructor(
        val why: Failure,
        val bytes: ByteCount,
    ) : Responded {
        override fun toString(): String = "SentNoAck($why, $bytes)"
    }
}

/** The promised request line of a server push, encoded into the PUSH_PROMISE field section. */
internal data class PushPromiseSpec(
    val method: Method,
    val scheme: Scheme,
    val authority: Authority,
    val path: RequestTarget,
    val promisedHeaders: Fields,
)

/** A server-side request/response pair handed to the `bindHttp3` request handler. */
class Http3ServerExchange internal constructor(
    val request: Http3ServerRequest,
    val response: Http3ServerResponse,
    // Sends a PUSH_PROMISE on this request stream + a push stream carrying the pushed response;
    // returns false when the client has not granted (enough) push credit. Provided by the connection.
    private val pushFn: suspend (PushPromiseSpec, suspend Http3ServerResponse.() -> Responded) -> Boolean,
) {
    /**
     * Initiate a server push (RFC 9114 §4.6) for [path]: send a PUSH_PROMISE on this request stream
     * and write the pushed response via [respond] on a fresh push stream. Returns `true` if the push
     * was promised, or `false` if the client granted no (or insufficient) push credit.
     *
     * Call this before finishing [response] — the PUSH_PROMISE rides this request stream before its
     * FIN. It returns as soon as the promise is on the wire; the pushed [respond] body is written
     * **concurrently** on the push stream, so pushing several resources doesn't block the main response.
     *
     * [authority] and [scheme] default to the originating request's. The pushed [respond] writes a
     * normal response (`send` or streaming, returning its [Responded]); the framework FINs the push stream when it returns. When it
     * throws, that push alone ends: its stream is reset with `H3_INTERNAL_ERROR`, and the connection and
     * this request go on.
     */
    suspend fun push(
        path: RequestTarget,
        authority: Authority = request.authority,
        method: Method = Method.Get,
        scheme: Scheme = request.scheme,
        promisedHeaders: Fields = Fields.Empty,
        respond: suspend Http3ServerResponse.() -> Responded,
    ): Boolean = pushFn(PushPromiseSpec(method, scheme, authority, path, promisedHeaders), respond)
}
