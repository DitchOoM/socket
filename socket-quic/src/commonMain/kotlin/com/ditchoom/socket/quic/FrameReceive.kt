package com.ditchoom.socket.quic

import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.flow.ReadPolicy

/**
 * Waits for the stream's next whole frame, as [framing] finds its end, decodes it with [decoder] in place, and runs
 * [block] on the value while the stream still holds the frame's bytes: a value that is a view of them is valid here and
 * only here. The stream's buffer grows to hold a frame in one piece, up to [maxFrameBytes]; the bytes after it stay
 * with the stream for the next read, so [receive] and [readKeeping] may take turns on one stream.
 *
 * A frame over the bound, one whose size [framing] cannot tell within it, or one [decoder] or [framing] throws on is
 * [ScopedRead.Broken] with its [QuicFrameFailure], and the stream is stopped with its connection's
 * [QuicAbortCodes.brokenFrame]. A length the peer declares over [maxFrameBytes] is refused once its prefix arrives. A
 * stream the peer finished inside a frame is [ScopedRead.Broken] with [QuicFrameFailure.Truncated]. A [maxFrameBytes]
 * outside one to [QuicReceiveStream.MAX_FRAME_BYTES] is [ScopedRead.Broken] with [QuicFrameFailure.BoundOutOfRange],
 * nothing read. Every other end is a [ScopedRead.End], a reset with its code.
 *
 * @throws QuicStreamClosedException after [QuicReceiveStream.stop].
 * @throws QuicStreamReadException with [QuicStreamReadError.ReadInProgress] for a read made while another is out.
 */
suspend inline fun <T, R> QuicReceiveStream.receive(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
    block: (T) -> R,
): ScopedRead<R> {
    when (val got = receiveNext(decoder, framing, maxFrameBytes, policy)) {
        is ScopedRead.NoData -> return ScopedRead.noData(got)
        is ReceivedFrame ->
            try {
                return ScopedRead.data(block(got.value))
            } finally {
                receiveDone()
            }
    }
}

/** The stream's next whole frame as an owned value of [codec], which finds the frame's end too; see [receive]. */
suspend inline fun <T> QuicReceiveStream.receive(
    codec: Codec<T>,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
): ScopedRead<T> = receive(codec, codec, maxFrameBytes, policy) { it }

/** A [ViewCodec]'s value is a view of the stream's bytes, which are the stream's again once the read returns. */
@Deprecated("A view does not outlive the read: use receive(decoder, framing, maxFrameBytes) { }", level = DeprecationLevel.ERROR)
suspend fun <T> QuicReceiveStream.receive(
    codec: ViewCodec<T>,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
): ScopedRead<T> = receive(codec, codec, maxFrameBytes, policy) { it }
