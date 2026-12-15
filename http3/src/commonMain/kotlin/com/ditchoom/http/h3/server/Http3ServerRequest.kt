package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Body
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.rejectIfReservedHttp2Frame
import com.ditchoom.http.h3.wireType
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.End
import kotlin.time.Duration

/**
 * An HTTP/3 request as seen by the **server** (RFC 9114 §4.1): the request-line pseudo-headers
 * ([method], [scheme], [authority], [path]) and regular [headers], decoded from the request's first
 * HEADERS frame, plus the body, a [ByteIn] read as a socket is (or collected whole with
 * [readFullBody]). A trailing field section is decoded into [trailers] and ends the body.
 *
 * Backed by the request stream's [Http3StreamReader]: the bytes a [body] read lends are the
 * reader's and valid only while its block runs. The server framework releases the
 * reader when the exchange completes.
 */
@OptIn(InternalIoApi::class)
class Http3ServerRequest internal constructor(
    val method: String,
    val scheme: String,
    val authority: String,
    val path: String,
    val headers: List<QpackHeaderField>,
    private val reader: Http3StreamReader,
    private val pool: BufferPool,
    private val readTimeout: Duration,
    // Decodes a trailing field section through the server's QPACK decoder (dynamic-table refs resolve).
    private val decodeFields: suspend (ReadBuffer) -> List<QpackHeaderField>,
    // What the request's content-length holds its content to (RFC 9114 §4.1.2).
    private val bound: BodyBound,
) {
    /** Trailing header fields, populated once a trailing HEADERS frame is reached (else null). */
    var trailers: List<QpackHeaderField>? = null
        private set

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
    val body: ByteIn = H3Body(BodyChunks())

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
                    bound.end()
                    trailers = section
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

    /**
     * Collect the entire request body into a single buffer. Each chunk is copied out of the borrowed
     * reader buffer, so the result is independent of the reader's lifetime. The caller owns the
     * returned buffer (release via `freeIfNeeded()`).
     */
    suspend fun readFullBody(): ReadBuffer {
        val chunks = mutableListOf<ReadBuffer>()
        var total = 0
        try {
            while (true) {
                val chunk = pullChunk() ?: break
                val n = chunk.remaining()
                val copy = pool.allocate((n.coerceAtLeast(1)).bytes)
                if (n > 0) copy.write(chunk)
                copy.resetForRead()
                chunks += copy
                total += n
            }
        } catch (t: Throwable) {
            // A body that failed is not returned short: what was copied goes back.
            for (chunk in chunks) chunk.freeIfNeeded()
            throw t
        }
        val out = pool.allocate((total.coerceAtLeast(1)).bytes)
        for (chunk in chunks) {
            if (chunk.remaining() > 0) out.write(chunk)
            chunk.freeIfNeeded()
        }
        out.resetForRead()
        return out
    }

    /** Drains any unread body so the request stream reaches its end before the response FIN. */
    internal suspend fun drain() {
        while (pullChunk() != null) { /* discard borrowed chunks */ }
    }
}
