package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.H3MessageReader
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.quic.StreamPriority
import com.ditchoom.sansio.Fields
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
@ExperimentalHttpApi
@IoDsl
@OptIn(InternalIoApi::class)
public class Http3Response internal constructor(
    public val status: Status,
    private val headerFields: H3Fields,
    private val stream: H3Stream,
    private val reader: Http3StreamReader,
    private val readTimeout: Duration,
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
     * stream, which replaces the request's Priority header).
     */
    public suspend fun reprioritize(priority: StreamPriority): Unit = onReprioritize(priority)

    /** [headers] as the lane lends them: with the name lookups of [com.ditchoom.http.NamedFields]. */
    internal val namedHeaders: com.ditchoom.http.NamedFields get() = headerFields

    /** The response's fields other than its pseudo-header fields, valid until [close]. */
    public val headers: Fields get() = headerFields

    private val content =
        H3MessageReader(reader, readTimeout, decodeFields, bound, Http3FrameContext.RESPONSE_BODY, onViolation, memory)

    /**
     * The trailing field section (RFC 9114 §4.1): [Trailers.NotReached] until the body has been read to its end, then
     * [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. Valid until [close].
     */
    public fun trailers(): Trailers = content.trailers()

    /**
     * The body, with every [ByteIn] verb: each read lends the next piece as it arrived, a DATA frame's payload or part
     * of one, and the end of the body is [com.ditchoom.outcome.End.PeerFinished]. A trailing HEADERS frame is decoded
     * into [trailers] and ends the body; unknown frames are skipped (RFC 9114 §9). A body the peer got wrong (RFC 9114
     * §4.1.2) fails its read with the [Http3StreamException], again on every later read, so a body that failed never
     * reads as complete.
     */
    public val body: ByteIn get() = content.body

    /**
     * Gives the response's memory back and ends the request: of a [body] not read to its end the server is told to send no more
     * (STOP_SENDING, RFC 9114 §4.1.1). Idempotent.
     */
    public fun close() {
        release()
        stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.LeftUnread)
    }

    /** Gives back the response's memory only: its stream is still somebody's to end. The reader gives the stream back what it holds. */
    internal fun release() {
        reader.release()
        headerFields.release()
        content.release()
    }

    /**
     * Cancel the request/response: reset the request stream with [Http3ErrorCode.REQUEST_CANCELLED]
     * (RFC 9114 §4.1 — RESET_STREAM + STOP_SENDING tell the server to stop producing the response)
     * and release the reader's buffers. Use this instead of [close] to abort an in-progress
     * response (e.g. the body is no longer wanted) rather than draining it to completion.
     */
    public suspend fun cancel() {
        release()
        stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
    }
}
