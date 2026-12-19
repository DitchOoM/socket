package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3DataPiece
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.requestAnswered
import com.ditchoom.quic.SendEnd

/**
 * The response side of a server [Http3ServerExchange] (RFC 9114 §4.1). Write a response either in one
 * shot with [send], or stream it: [sendHeaders] (the `:status` pseudo-header is added automatically),
 * then zero or more [writeBody] DATA frames, an optional [sendTrailers], and the framework FINs the
 * send side when the request handler returns. If the handler sends nothing, a minimal `500` is emitted.
 */
class Http3ServerResponse internal constructor(
    private val stream: H3Stream,
    // Encodes a field section through the server's QPACK (dynamic when capacity > 0, else static).
    private val encodeSection: suspend (List<QpackHeaderField>) -> ReadBuffer,
) {
    private val piece = Http3DataPiece()

    private var headersSent = false
    private var finished = false

    /** Send the response HEADERS frame: `:status` first (RFC 9114 §4.3.1), then [headers]. Once only. */
    suspend fun sendHeaders(
        status: Int,
        headers: List<QpackHeaderField> = emptyList(),
    ) = sendHeaders(status, headers, SendEnd.More)

    private suspend fun sendHeaders(
        status: Int,
        headers: List<QpackHeaderField>,
        end: SendEnd,
    ) {
        check(!headersSent) { "response HEADERS already sent" }
        check(!finished) { "response already finished" }
        val fields =
            buildList {
                add(QpackHeaderField(":status", status.toString()))
                addAll(headers)
            }
        val section = encodeSection(fields)
        try {
            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(section), end)
        } finally {
            section.freeIfNeeded()
        }
        headersSent = true
        stream.flightSent()
        stream.watch.requestAnswered(H3Role.Server, stream, status)
    }

    /**
     * Send [chunk]'s remaining bytes as response-body DATA frames. Call [sendHeaders] first. [chunk] is read in place
     * and never moved; it stays the caller's.
     */
    suspend fun writeBody(chunk: ReadBuffer) {
        check(headersSent) { "call sendHeaders before writeBody" }
        check(!finished) { "response already finished" }
        Http3StreamWriter.writeBody(stream, chunk, piece, SendEnd.More)
    }

    /** Send a trailing field section (RFC 9114 §4.1). Ends the body; no DATA may follow. */
    suspend fun sendTrailers(trailers: List<QpackHeaderField>) {
        check(headersSent) { "call sendHeaders before sendTrailers" }
        check(!finished) { "response already finished" }
        val section = encodeSection(trailers)
        try {
            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(section))
        } finally {
            section.freeIfNeeded()
        }
    }

    /** Buffered convenience: HEADERS (`:status` + [headers]), the body as DATA frames when there is one, then finish. */
    suspend fun send(
        status: Int,
        headers: List<QpackHeaderField> = emptyList(),
        body: ReadBuffer? = null,
    ) {
        if (body == null || body.remaining() == 0) {
            sendHeaders(status, headers, SendEnd.Finish)
        } else {
            sendHeaders(status, headers, SendEnd.More)
            check(!finished) { "response already finished" }
            Http3StreamWriter.writeBody(stream, body, piece, SendEnd.Finish)
        }
        finished = true
    }

    /** FIN the send side, emitting a minimal `500` first if the handler sent no HEADERS. Idempotent. */
    internal suspend fun finish() {
        if (finished) return
        if (!headersSent) sendHeaders(500)
        stream.finish()
        finished = true
    }
}

/** The promised request line of a server push, encoded into the PUSH_PROMISE field section. */
internal data class PushPromiseSpec(
    val method: String,
    val scheme: String,
    val authority: String,
    val path: String,
    val promisedHeaders: List<QpackHeaderField>,
)

/** A server-side request/response pair handed to the `bindHttp3` request handler. */
class Http3ServerExchange internal constructor(
    val request: Http3ServerRequest,
    val response: Http3ServerResponse,
    // Sends a PUSH_PROMISE on this request stream + a push stream carrying the pushed response;
    // returns false when the client has not granted (enough) push credit. Provided by the connection.
    private val pushFn: suspend (PushPromiseSpec, suspend Http3ServerResponse.() -> Unit) -> Boolean,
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
     * normal response (`send` or streaming); the framework FINs the push stream when it returns. When it
     * throws, that push alone ends: its stream is reset with `H3_INTERNAL_ERROR`, and the connection and
     * this request go on.
     */
    suspend fun push(
        path: String,
        authority: String = request.authority,
        method: String = "GET",
        scheme: String = request.scheme,
        promisedHeaders: List<QpackHeaderField> = emptyList(),
        respond: suspend Http3ServerResponse.() -> Unit,
    ): Boolean = pushFn(PushPromiseSpec(method, scheme, authority, path, promisedHeaders), respond)
}
