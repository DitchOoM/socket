package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Trailers
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.End
import kotlin.time.Duration

/**
 * The content of one message after its head (RFC 9114 §4.1), read from its request stream: DATA frames as the body, then at most one
 * trailing field section. The one reader a client's response and a server's request share, since they differ in no frame they accept.
 *
 * [body] lends each piece as it arrived (the stream reader's own bytes, valid until the next read). A trailing HEADERS frame is decoded
 * through [decodeFields] (the connection's QPACK decoder, so dynamic-table references resolve), checked, and ends the body; unknown
 * frames are skipped (RFC 9114 §9) and a reserved HTTP/2 type is FRAME_UNEXPECTED. A body the peer got wrong (§4.1.2) fails its read
 * with the [Http3StreamException], again on every later read, so a body that failed never reads as complete.
 *
 * [context] says whose body it is: a PUSH_PROMISE in a response names a push id none was granted (§7.2.5); in a request it is one more
 * frame that cannot be there. [onViolation] answers a failed body (the connection's end, or this stream's reset) before the throw.
 */
@OptIn(InternalIoApi::class)
internal class H3MessageReader(
    private val reader: Http3StreamReader,
    private val readTimeout: Duration,
    private val decodeFields: suspend (ReadBuffer) -> ReceivedSection,
    private val bound: BodyBound,
    private val context: Http3FrameContext,
    private val onViolation: suspend (Http3StreamException) -> Unit,
    memory: BufferFactory,
) {
    private var trailers: Trailers = Trailers.NotReached
    private var trailerFields: H3Fields = H3Fields.None
    private var bodyDone = false
    private var failure: Http3StreamException? = null

    /** [Trailers.NotReached] until [body] was read to its end, then [Trailers.Received] when a trailing HEADERS frame ended it and [Trailers.None] when the stream's last DATA did. */
    fun trailers(): Trailers = trailers

    val body: ReceiveStream = H3Body(BodyChunks(), memory)

    private inner class BodyChunks : ChunkReads {
        override suspend fun next(deadline: Duration): Any = pullChunk() ?: End.PeerFinished

        // The payload is the reader's, not ours to free.
        override fun giveBack(bytes: ReadBuffer) = Unit

        // The stream's own bytes, reused for its next piece: a reader that keeps them copies them.
        override fun handOver(bytes: ReadBuffer): ByteSegments? = null
    }

    /** The next piece of the body, or null at its end: the stream's own bytes (borrowed), valid until the next call. */
    suspend fun pullChunk(): ReadBuffer? {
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
                // A PUSH_PROMISE names a push id above the maximum granted; none was (RFC 9114 §7.2.5).
                is Http3Frame.PushPromise ->
                    throw Http3StreamException(
                        if (context == Http3FrameContext.RESPONSE_BODY) {
                            Http3Violation.PushDisabled
                        } else {
                            Http3Violation.UnexpectedFrame(frame.wireType, context)
                        },
                    )
                // GREASE/unknown extension frames MUST be ignored (RFC 9114 §9); a reserved HTTP/2 frame
                // type (PRIORITY/PING/WINDOW_UPDATE/CONTINUATION) is H3_FRAME_UNEXPECTED (§7.1).
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                // Only DATA and a trailing HEADERS section are valid in a message body; anything else
                // (SETTINGS, GOAWAY, a second leading HEADERS, …) on a request stream is H3_FRAME_UNEXPECTED (§4.1).
                else -> throw Http3StreamException(Http3Violation.UnexpectedFrame(frame.wireType, context))
            }
        }
    }

    /** Gives the trailers' memory back. */
    fun release() = trailerFields.release()

    /** Drains any unread body so the request stream reaches its end before the response FIN. */
    suspend fun drain() {
        while (pullChunk() != null) { /* discard borrowed chunks */ }
    }
}
