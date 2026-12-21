package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Body
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.h3.rejectIfReservedHttp2Frame
import com.ditchoom.http.h3.wireType
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.End
import com.ditchoom.quic.StreamPriority
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.CompletableDeferred
import kotlin.time.Duration

/**
 * An HTTP/3 response (RFC 9114 §4.1).
 *
 * [status] and [headers] are decoded from the response's first HEADERS frame (the `:status`
 * pseudo-header and the regular fields, respectively). The body is [body], a [ByteIn] read as a socket is
 * (`body.readEach { readInto(out) }`), or kept whole with `body.retainAll(limit)` (the pieces, closed by you, `contiguous()` for one buffer), or read whole in place with `body.readAll(limit) { all -> ... }`, which holds every chunk for the block and releases them after. A trailing field section
 * (RFC 9114 §4.1) is decoded into [trailers] and ends the body.
 *
 * Backed by the request stream's [Http3StreamReader]: the bytes a [body] read lends are the reader's own
 * and valid only while its block runs. [close] releases the reader's
 * buffers — always call it (directly or after `body.retainAll(limit)` or `body.readAll(limit) { ... }`) once done.
 */
@IoDsl
@OptIn(InternalIoApi::class)
class Http3Response internal constructor(
    val status: Status,
    private val headerFields: H3Fields,
    private val stream: H3Stream,
    private val reader: Http3StreamReader,
    private val readTimeout: Duration,
    // Handles a PUSH_PROMISE frame interleaved in the response (RFC 9114 §7.2.5): registers the
    // promise on the connection and emits the push. Null for a *pushed* response's own body — a
    // push stream MUST NOT carry PUSH_PROMISE, so one there is H3_FRAME_UNEXPECTED.
    private val onPushPromise: (suspend (Http3Frame.PushPromise) -> Unit)?,
    // Decodes a trailing field section through the connection's QPACK decoder (so dynamic-table
    // references in trailers resolve, and the decoder emits a Section Ack for the trailer section).
    private val decodeFields: suspend (ReadBuffer) -> ReceivedSection,
    // What the response's content-length holds its content to (RFC 9114 §4.1.2).
    private val bound: BodyBound,
    // Answers a body the peer got wrong as RFC 9114 says: the connection's end, or this stream's reset.
    private val onViolation: suspend (Http3StreamException) -> Unit,
    // Tells the server the request's new priority (a PRIORITY_UPDATE), and schedules our own sends on its stream the same way.
    private val onReprioritize: suspend (StreamPriority) -> Unit,
    // The connection's injected factory: where a body read that keeps pieces copies them (the stream's own bytes are not handed over).
    private val memory: BufferFactory,
) {
    /**
     * Asks the server to send the rest of this response as [priority] says (RFC 9218 §7.1: a PRIORITY_UPDATE on the control
     * stream, which replaces the request's Priority header). A pushed response's priority is the server's, so this does nothing there.
     */
    suspend fun reprioritize(priority: StreamPriority) = onReprioritize(priority)

    /** The response's fields other than its pseudo-header fields, valid until [close]. */
    val headers: Fields get() = headerFields

    private var trailers: Trailers = Trailers.NotReached
    private var trailerFields: H3Fields = H3Fields.None

    /**
     * The trailing field section (RFC 9114 §4.1): [Trailers.NotReached] until the body has been read to its end, then
     * [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. Valid until [close].
     */
    fun trailers(): Trailers = trailers

    private var bodyDone = false

    // The failure that ended the body, kept: every later read fails with it, so a body that failed never reads as complete.
    private var failure: Http3StreamException? = null

    // Completed by close()/cancel(). For a *pushed* response the push-stream coroutine awaits this
    // ([awaitClosed]) before its stream ends, so the body can stream lazily
    // while the stream stays open. For a normal response nothing awaits it — completing is harmless.
    private val closedSignal = CompletableDeferred<Unit>()

    /**
     * The body, with every [ByteIn] verb: each read lends the next piece as it arrived, a DATA frame's payload or part
     * of one, and the end of the body is [com.ditchoom.outcome.End.PeerFinished]. A trailing HEADERS frame is decoded
     * into [trailers] and ends the body; unknown frames are skipped (RFC 9114 §9). A body the peer got wrong (RFC 9114
     * §4.1.2) fails its read with the [Http3StreamException], again on every later read, so a body that failed never
     * reads as complete.
     */
    val body: ByteIn = H3Body(BodyChunks(), memory)

    private inner class BodyChunks : ChunkReads {
        override suspend fun next(deadline: Duration): Any = pullChunk() ?: End.PeerFinished

        // The payload is the reader's, not ours to free.
        override fun giveBack(bytes: ReadBuffer) = Unit

        // The stream's own bytes, reused for its next piece: a reader that keeps them copies them.
        override fun handOver(bytes: ReadBuffer): ByteSegments? = null
    }

    /** The next piece of the body, or null at its end: the stream's own bytes (borrowed), valid until the next call. */
    private suspend fun pullChunk(): ReadBuffer? {
        failure?.let { throw it }
        if (bodyDone) return null
        try {
            return readChunk()
        } catch (e: Http3StreamException) {
            bodyDone = true
            failure = e
            onViolation(e)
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
                // PUSH_PROMISE may be interleaved among a request-stream response's body frames
                // (RFC 9114 §7.2.5). Route it to the connection's handler and keep reading the body;
                // on a pushed response (onPushPromise == null) it is H3_FRAME_UNEXPECTED instead.
                is Http3Frame.PushPromise -> {
                    val handler =
                        onPushPromise
                            ?: throw Http3StreamException(
                                Http3Violation.UnexpectedFrame(Http3FrameType.PUSH_PROMISE, Http3FrameContext.PUSH_STREAM),
                            )
                    handler(frame)
                }
                // GREASE/unknown frame types are ignored (RFC 9114 §9); a reserved HTTP/2 type is
                // FRAME_UNEXPECTED.
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                // Only DATA and a trailing HEADERS section are valid in a response body; anything
                // else (SETTINGS, GOAWAY, …) on a request stream is H3_FRAME_UNEXPECTED (§4.1).
                else ->
                    throw Http3StreamException(
                        Http3Violation.UnexpectedFrame(frame.wireType, Http3FrameContext.RESPONSE_BODY),
                    )
            }
        }
    }

    /** Release the underlying reader's buffers. Idempotent at the [Http3StreamReader] level. */
    fun close() {
        closedSignal.complete(Unit)
        reader.release()
        headerFields.release()
        trailerFields.release()
        stream.leaveFlight()
    }

    /**
     * Suspends until [close] or [cancel] is called. Used by the push-stream handler to keep a pushed
     * response's stream alive until the application is done reading its body. Internal — not part of
     * the response-consumer API.
     */
    internal suspend fun awaitClosed() = closedSignal.await()

    /**
     * Cancel the request/response: reset the request stream with [Http3ErrorCode.REQUEST_CANCELLED]
     * (RFC 9114 §4.1 — RESET_STREAM + STOP_SENDING tell the server to stop producing the response)
     * and release the reader's buffers. Use this instead of [close] to abort an in-progress
     * response (e.g. the body is no longer wanted) rather than draining it to completion.
     */
    suspend fun cancel() {
        // The reader gives the stream back what it holds before the stream is stopped.
        closedSignal.complete(Unit)
        reader.release()
        headerFields.release()
        trailerFields.release()
        stream.reset(Http3ErrorCode.REQUEST_CANCELLED)
        stream.leaveFlight()
    }
}
