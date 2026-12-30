package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.H3MessageReader
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.outcome.End
import kotlin.time.Duration

/**
 * An HTTP/3 request as seen by the **server** (RFC 9114 §4.1), as the shared lane's [ServerRequest]: the [head] (the method, the `:path` as
 * the target, the regular fields) decoded from the request's first HEADERS frame, the [scheme] pseudo-header, the [authority] and the
 * body, read as a socket is. A trailing field section is decoded into [trailers] and ends the body.
 *
 * Backed by the request stream's [Http3StreamReader]: the bytes a [body] read lends are the reader's and valid only while its block
 * runs. The server framework releases the reader when the exchange completes.
 */
@OptIn(InternalIoApi::class)
internal class Http3ServerRequest(
    override val head: RequestHead,
    val scheme: Scheme,
    override val authority: RequestAuthority,
    private val headerFields: H3Fields,
    private val reader: Http3StreamReader,
    private val readTimeout: Duration,
    // Decodes a trailing field section through the server's QPACK decoder (dynamic-table refs resolve).
    private val decodeFields: suspend (ReadBuffer) -> ReceivedSection,
    // What the request's content-length holds its content to (RFC 9114 §4.1.2).
    private val bound: BodyBound,
    // The connection's injected factory: where a body read that keeps pieces copies them (the stream's own bytes are not handed over).
    private val memory: BufferFactory,
) : ServerRequest {
    private val content =
        H3MessageReader(reader, readTimeout, decodeFields, bound, Http3FrameContext.REQUEST_BODY, onViolation = {}, memory)

    /**
     * The trailing field section (RFC 9114 §4.1): [Trailers.NotReached] until the body has been read to its end, then
     * [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. Valid for the exchange.
     */
    override fun trailers(): Trailers = content.trailers()

    /**
     * The request body, with every [ByteIn][com.ditchoom.io.ByteIn] verb as a socket's: each read lends the next piece as it arrived, a DATA
     * frame's payload or part of one, and the end of the body is [End.PeerFinished]. A trailing HEADERS frame is decoded
     * into [trailers] and ends the body; unknown frames are skipped (RFC 9114 §9). A body the peer got wrong fails its
     * read with the [Http3StreamException], again on every later read. The bytes lent are the stream's own, valid only
     * while the read's block runs.
     */
    override val body: ReceiveStream get() = content.body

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
