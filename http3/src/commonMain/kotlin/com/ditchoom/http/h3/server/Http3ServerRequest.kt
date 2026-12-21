package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Body
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.h3.rejectIfReservedHttp2Frame
import com.ditchoom.http.h3.wireType
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.ChunkReads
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

    private var trailers: Trailers = Trailers.NotReached
    private var trailerFields: H3Fields = H3Fields.None

    /**
     * The trailing field section (RFC 9114 §4.1): [Trailers.NotReached] until the body has been read to its end, then
     * [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. Valid for the exchange.
     */
    fun trailers(): Trailers = trailers

    private var bodyDone = false

    // The failure that ended the body, kept: every later read, [drain] included, fails with it, so the exchange resets the stream.
    private var failure: Http3StreamException? = null

    /**
     * The request body, with every [ByteIn] verb as a socket's: each read lends the next piece as it arrived, a DATA
     * frame's payload or part of one, and the end of the body is [End.PeerFinished]. A trailing HEADERS frame is decoded
     * into [trailers] and ends the body; unknown frames are skipped (RFC 9114 §9). A body the peer got wrong fails its
     * read with the [Http3StreamException], again on every later read. The bytes lent are the stream's own, valid only
     * while the read's block runs.
     */
    val body: ByteIn = H3Body(BodyChunks(), memory)

    private inner class BodyChunks : ChunkReads {
        override suspend fun next(deadline: Duration): Any = pullChunk() ?: End.PeerFinished

        // The payload is the reader's, not ours to free.
        override fun giveBack(bytes: ReadBuffer) = Unit

        // The stream's own bytes, reused for its next piece: a reader that keeps them copies them.
        override fun handOver(bytes: ReadBuffer): ByteSegments? = null
    }

    private suspend fun pullChunk(): ReadBuffer? {
        failure?.let { throw it }
        if (bodyDone) return null
        try {
            return readChunk()
        } catch (e: Http3StreamException) {
            bodyDone = true
            failure = e
            throw e
        }
    }

    private suspend fun readChunk(): ReadBuffer? {
        while (true) {
            when (val frame = reader.nextFrame(readTimeout)) {
                null -> {
                    bound.end()
                    trailers = Trailers.None
                    bodyDone = true
                    return null
                }
                is Http3Frame.Data -> {
                    bound.accept(frame.payload.remaining())
                    return frame.payload
                }
                is Http3Frame.Headers -> {
                    val section = decodeFields(frame.encodedFieldSection)
                    Http3MessageRules.trailers(section)
                    val received = section.fields
                    try {
                        bound.end()
                    } catch (t: Throwable) {
                        received.release()
                        throw t
                    }
                    trailerFields = received
                    trailers = Trailers.Received(received)
                    bodyDone = true
                    return null
                }
                // GREASE/unknown extension frames MUST be ignored (RFC 9114 §9); a reserved HTTP/2 frame
                // type (PRIORITY/PING/WINDOW_UPDATE/CONTINUATION) is H3_FRAME_UNEXPECTED (§7.1).
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                // Only DATA and a trailing HEADERS section are valid in a request body; anything else
                // (SETTINGS, GOAWAY, a second leading HEADERS, …) on a request stream is H3_FRAME_UNEXPECTED.
                else ->
                    throw Http3StreamException(
                        Http3Violation.UnexpectedFrame(frame.wireType, Http3FrameContext.REQUEST_BODY),
                    )
            }
        }
    }

    /** Gives the head's and the trailers' memory back, once the exchange is over. */
    internal fun release() {
        headerFields.release()
        trailerFields.release()
    }

    /** Drains any unread body so the request stream reaches its end before the response FIN. */
    internal suspend fun drain() {
        while (pullChunk() != null) { /* discard borrowed chunks */ }
    }
}
