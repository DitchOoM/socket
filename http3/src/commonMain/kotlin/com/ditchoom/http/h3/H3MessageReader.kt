package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Trailers
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.quic.WaitEnd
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

    val body: ReceiveStream = H3Body(BodyChunks(), memory, reader.clock)

    private inner class BodyChunks : ChunkReads {
        // A read's own deadline when it is the nearer one: it passes for that read alone, and the body can be read again.
        override suspend fun next(deadline: Duration): Any =
            try {
                pull(reader.begins(if (deadline < readTimeout) deadline else readTimeout))
            } catch (passed: WaitPassed) {
                // A server's wait for content ends the read as its own deadline does, in every version: the handler may still answer.
                if (deadline >= readTimeout && context == Http3FrameContext.RESPONSE_BODY) throw reader.readDeadlinePassed(readTimeout)
                DeadlinePassed(0)
            }

        // The payload is the reader's, not ours to free.
        override fun giveBack(bytes: ReadBuffer) = Unit

        // The stream's own bytes, reused for its next piece: a reader that keeps them copies them.
        override fun handOver(bytes: ReadBuffer): ByteSegments? = null
    }

    // Inline: a piece's read is one suspended frame above the reader's, whoever reads it.

    /** The next piece of the body [until] the wait is over, or [End.PeerFinished]: the stream's own bytes (borrowed), valid until the next call. */
    private suspend inline fun pull(until: WaitEnd): Any {
        failure?.let { throw it }
        if (bodyDone) return End.PeerFinished
        reader.reading(StreamFrames.Content)
        return try {
            val frame = reader.nextFrame(until)
            if (frame is Http3Frame.Data) {
                bound.accept(frame.payload.remaining())
                frame.payload
            } else {
                ended(frame)
            }
        } catch (e: Http3StreamException) {
            bodyDone = true
            failure = e
            onViolation(e)
            throw e
        }
    }

    // The body's end is the stream's or a trailing HEADERS section; any other frame but DATA breaks a rule.
    private suspend fun ended(by: Http3Frame?): End {
        when (by) {
            null -> {
                bound.end()
                trailers = Trailers.None
            }
            is Http3Frame.Headers -> {
                val section = decodeFields(by.encodedFieldSection)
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
            }
            // A PUSH_PROMISE names a push id above the maximum granted; none was (RFC 9114 §7.2.5).
            is Http3Frame.PushPromise ->
                throw Http3StreamException(
                    if (context == Http3FrameContext.RESPONSE_BODY) {
                        Http3Violation.Ids.PushDisabled
                    } else {
                        Http3Violation.Placement.UnexpectedFrame(by.wireType, context)
                    },
                )
            // The reader ignores GREASE and unknown extension frames (RFC 9114 §9): this one is of a reserved HTTP/2 type
            // (PRIORITY/PING/WINDOW_UPDATE/CONTINUATION), which is H3_FRAME_UNEXPECTED (§7.1).
            is Http3Frame.Unknown -> throw Http3StreamException(Http3Violation.Placement.ReservedHttp2Frame(by.type))
            // Only DATA and a trailing HEADERS section are valid in a message body; anything else
            // (SETTINGS, GOAWAY, a second leading HEADERS, …) on a request stream is H3_FRAME_UNEXPECTED (§4.1).
            else -> throw Http3StreamException(Http3Violation.Placement.UnexpectedFrame(by.wireType, context))
        }
        bodyDone = true
        return End.PeerFinished
    }

    /** Gives the trailers' memory back. */
    fun release() = trailerFields.release()

    /**
     * Drains any unread body so the request stream reaches its end before the response FIN. Nobody has anything of it, so all of it has the
     * one wait a read has; what comes later is left to the stream's end.
     */
    suspend fun drain() =
        reader.waiting({ readTimeout }) { until ->
            while (true) {
                val piece = pull(until)
                if (piece !is ReadBuffer) break
                reader.discarded(piece.remaining())
                if (reader.isOver(until)) throw WaitPassed()
            }
        }
}
