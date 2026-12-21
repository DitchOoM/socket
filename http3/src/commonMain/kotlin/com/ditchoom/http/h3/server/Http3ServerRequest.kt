package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.H3MessageReader
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import kotlin.time.Duration

/**
 * An HTTP/3 request as seen by the **server** (RFC 9114 §4.1): the request-line pseudo-headers
 * ([method], [scheme], [authority], [path]) and regular [headers], decoded from the request's first
 * HEADERS frame, plus the body, a [ByteIn] read as a socket is (or kept whole with
 * `body.retainAll(limit)`, or read whole in place with `body.readAll(limit) { all -> ... }`). A trailing field section is decoded into [trailers] and ends the body.
 *
 * Backed by the request stream's [Http3StreamReader]: the bytes a [body] read lends are the
 * reader's and valid only while its block runs. The server framework releases the
 * reader when the exchange completes.
 */
@OptIn(InternalIoApi::class)
class Http3ServerRequest internal constructor(
    val method: Method,
    val scheme: Scheme,
    val authority: Authority,
    val path: RequestTarget,
    private val headerFields: H3Fields,
    private val reader: Http3StreamReader,
    private val readTimeout: Duration,
    // Decodes a trailing field section through the server's QPACK decoder (dynamic-table refs resolve).
    private val decodeFields: suspend (ReadBuffer) -> ReceivedSection,
    // What the request's content-length holds its content to (RFC 9114 §4.1.2).
    private val bound: BodyBound,
    // The connection's injected factory: where a body read that keeps pieces copies them (the stream's own bytes are not handed over).
    private val memory: BufferFactory,
) {
    /** The request's fields other than its pseudo-header fields, valid for the exchange. */
    val headers: Fields get() = headerFields

    private val content =
        H3MessageReader(reader, readTimeout, decodeFields, bound, Http3FrameContext.REQUEST_BODY, onViolation = {}, memory)

    /**
     * The trailing field section (RFC 9114 §4.1): [Trailers.NotReached] until the body has been read to its end, then
     * [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. Valid for the exchange.
     */
    fun trailers(): Trailers = content.trailers()

    /**
     * The request body, with every [ByteIn] verb as a socket's: each read lends the next piece as it arrived, a DATA
     * frame's payload or part of one, and the end of the body is [End.PeerFinished]. A trailing HEADERS frame is decoded
     * into [trailers] and ends the body; unknown frames are skipped (RFC 9114 §9). A body the peer got wrong fails its
     * read with the [Http3StreamException], again on every later read. The bytes lent are the stream's own, valid only
     * while the read's block runs.
     */
    val body: ByteIn get() = content.body

    /** Gives the head's and the trailers' memory back, once the exchange is over. */
    internal fun release() {
        headerFields.release()
        content.release()
    }

    /** Drains any unread body so the request stream reaches its end before the response FIN. */
    internal suspend fun drain() {
        content.drain()
    }
}
