package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.stream.StreamProcessor

/**
 * Waits for the stream's next whole frame, as [framing] finds its end, decodes it with [decoder] in place, and runs
 * [block] on the value while the stream still holds the frame's bytes: a value that is a view of them is valid here and
 * only here. A frame is held in one piece up to [maxFrameBytes] (at least one byte); the bytes after it stay with the
 * stream for the next read, so [receive] and [readKeeping] may take turns on one stream.
 *
 * A frame over the bound, one whose size [framing] cannot tell within it, or one [decoder] throws on is
 * [ScopedRead.Broken] with its [QuicFrameFailure], and the stream is stopped; a stream the peer finished inside a frame
 * is [ScopedRead.Broken] with [QuicFrameFailure.Truncated]. Every other end is a [ScopedRead.End], a reset with its code.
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
    val cap = frameCap(maxFrameBytes)
    var atLeast = ReadAtLeast.Any
    var held = 0
    while (true) {
        val next = readNextKeeping(policy, atLeast)
        if (next !is ReadBuffer) return frameless(next as ScopedRead.NoData, held)
        when (val frame = heldFrame(next, framing, cap)) {
            is HeldFrame.Partial -> {
                held = next.remaining()
                atLeast = frame.atLeast
                readKept(next)
            }
            is HeldFrame.Refused -> {
                readKept(next)
                return broke(frame.failure)
            }
            is HeldFrame.Whole -> {
                val decoded = decodeHeld(decoder, next, frame.bytes)
                if (decoded is DecodeRefused) {
                    readKept(next)
                    return broke(decoded.failure)
                }
                try {
                    @Suppress("UNCHECKED_CAST")
                    return ScopedRead.data(block(decoded as T))
                } finally {
                    readKept(next)
                }
            }
        }
    }
}

/** The stream's next whole frame as an owned value of [codec], which finds the frame's end too; see [receive]. */
suspend fun <T> QuicReceiveStream.receive(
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

/** The most bytes a frame is held in one piece for, given the caller's bound. */
@PublishedApi
internal fun frameCap(maxFrameBytes: Int): Int = maxFrameBytes.coerceIn(1, ReadAtLeast.MAX_BYTES)

/** Where the stream's held bytes stand against the next frame. */
@PublishedApi
internal sealed interface HeldFrame {
    /** The whole frame is held: its first [bytes]. */
    class Whole(
        val bytes: Int,
    ) : HeldFrame

    /** Part of a frame is held: the next read waits for [atLeast]. */
    class Partial(
        val atLeast: ReadAtLeast,
    ) : HeldFrame

    /** The frame can never be read, as [failure] says. */
    class Refused(
        val failure: QuicFrameFailure,
    ) : HeldFrame
}

/** A decoder's refusal of a frame, kept apart from any value it decodes. */
@PublishedApi
internal class DecodeRefused(
    val failure: QuicFrameFailure,
)

/** Finds the next frame's end in [bytes], from their position, with [framing], never past [cap]. */
@PublishedApi
internal fun heldFrame(
    bytes: ReadBuffer,
    framing: FrameDetector,
    cap: Int,
): HeldFrame {
    val held = bytes.remaining()
    return when (val peek = framing.peekFrameSize(HeldBytes(bytes))) {
        is PeekResult.Complete ->
            when {
                peek.bytes > cap -> HeldFrame.Refused(QuicFrameFailure.Oversized(peek.bytes.toLong(), cap.toLong()))
                peek.bytes > held -> HeldFrame.Partial(ReadAtLeast.of(peek.bytes))
                else -> HeldFrame.Whole(peek.bytes)
            }
        is PeekResult.NeedsMoreData ->
            if (held >= cap) HeldFrame.Refused(QuicFrameFailure.Unsized(cap.toLong())) else HeldFrame.Partial(ReadAtLeast.moreThan(held))
        is PeekResult.NoFraming -> HeldFrame.Refused(QuicFrameFailure.Unframed)
    }
}

/** Decodes the first [size] of [bytes] and moves [bytes] past them; what [decoder] throws is a [DecodeRefused]. */
@PublishedApi
internal fun <T> decodeHeld(
    decoder: Decoder<T>,
    bytes: ReadBuffer,
    size: Int,
): Any? {
    val frame = bytes.readBytes(size)
    return try {
        decoder.decode(frame, DecodeContext.Empty)
    } catch (rejected: Exception) {
        DecodeRefused(QuicFrameFailure.Rejected(rejected))
    }
}

/** What a receive answers when the stream gave no bytes: an end inside a frame of [held] bytes is a truncated frame. */
@PublishedApi
internal fun frameless(
    why: ScopedRead.NoData,
    held: Int,
): ScopedRead<Nothing> =
    when (why) {
        is ScopedRead.End.PeerFinished ->
            if (held > 0) ScopedRead.noData(ScopedRead.Broken(QuicFrameFailure.Truncated(held.toLong()))) else ScopedRead.noData(why)
        else -> ScopedRead.noData(why)
    }

/** A frame the stream can never give: the stream is stopped, and the read answers [failure]. */
@PublishedApi
internal fun QuicReceiveStream.broke(failure: QuicFrameFailure): ScopedRead<Nothing> {
    stop(BROKEN_FRAME_CODES.brokenFrame)
    return ScopedRead.noData(ScopedRead.Broken(failure))
}

private val BROKEN_FRAME_CODES = QuicAbortCodes()

/** The bytes a receive holds, as the [StreamProcessor] a [FrameDetector] peeks; reads move [bytes]. */
private class HeldBytes(
    private val bytes: ReadBuffer,
) : StreamProcessor {
    override fun append(chunk: ReadBuffer) = throw UnsupportedOperationException()

    override fun available(): Int = bytes.remaining()

    override fun peekByte(offset: Int): Byte = bytes[bytes.position() + offset]

    override fun peekShort(offset: Int): Short = bytes.getShort(bytes.position() + offset)

    override fun peekInt(offset: Int): Int = bytes.getInt(bytes.position() + offset)

    override fun peekLong(offset: Int): Long = bytes.getLong(bytes.position() + offset)

    override fun peekBuffer(
        offset: Int,
        maxBytes: Int,
    ): ReadBuffer? {
        val size = minOf(maxBytes, bytes.remaining() - offset)
        if (size <= 0) return null
        val view = bytes.slice()
        view.position(offset)
        view.setLimit(offset + size)
        return view.slice()
    }

    override fun peekMismatch(pattern: ReadBuffer): Int {
        val size = pattern.remaining()
        val common = minOf(size, available())
        for (i in 0 until common) if (peekByte(i) != pattern[pattern.position() + i]) return i
        return if (available() < size) available() else MATCHED
    }

    override fun peekMatches(pattern: ReadBuffer): Boolean = peekMismatch(pattern) == MATCHED

    override fun readByte(): Byte = bytes.readByte()

    override fun readUnsignedByte(): Int = bytes.readByte().toInt() and BYTE_MASK

    override fun readShort(): Short = bytes.readShort()

    override fun readInt(): Int = bytes.readInt()

    override fun readLong(): Long = bytes.readLong()

    override fun readBuffer(size: Int): ReadBuffer = bytes.readBytes(size)

    override fun <T> readBufferScoped(
        size: Int,
        block: ReadBuffer.() -> T,
    ): T = bytes.readBytes(size).block()

    override fun skip(count: Int) = bytes.position(bytes.position() + count)

    override fun release() = Unit

    private companion object {
        const val MATCHED = -1
        const val BYTE_MASK = 0xFF
    }
}
