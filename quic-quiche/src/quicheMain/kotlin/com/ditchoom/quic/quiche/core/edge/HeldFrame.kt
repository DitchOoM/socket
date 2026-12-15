@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.FrameSlot
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.ScopedRead

/** Where a receive's held bytes stand against the next frame: whole, a part that needs more, or never readable. */
internal sealed interface HeldFrame {
    /** The whole frame is held: its first [bytes]. */
    class Whole(
        val bytes: Int,
    ) : HeldFrame

    /** Part of a frame is held: the next read waits for [need] bytes in one piece. */
    class Partial(
        val need: Int,
    ) : HeldFrame

    /** The frame can never be read, as [failure] says. */
    class Refused(
        val failure: QuicFrameFailure,
    ) : HeldFrame
}

/**
 * Finds the next frame's end in [bytes], from their position, with [framing], never past [bound]: a length declared
 * over [bound] is refused as soon as it can be read. What [framing] throws refuses the frame too, and so does a size
 * under one byte, which no frame has.
 */
internal fun heldFrame(
    bytes: ReadBuffer,
    framing: FrameDetector,
    bound: Int,
): HeldFrame {
    val held = bytes.remaining()
    val framed =
        userCode(failed = { rejected -> return HeldFrame.Refused(QuicFrameFailure.Rejected(rejected)) }) {
            framing.frameSize(HeldBytes(bytes))
        }
    return framed.foldTotal(
        declared = { total ->
            when {
                total < 1 -> HeldFrame.Refused(QuicFrameFailure.Unframed)
                total > bound -> HeldFrame.Refused(QuicFrameFailure.Oversized(total.bytes, bound.toLong().bytes))
                total > held -> HeldFrame.Partial(total.toInt())
                else -> HeldFrame.Whole(total.toInt())
            }
        },
        needsMoreData = {
            if (held >= bound) HeldFrame.Refused(QuicFrameFailure.Unsized(bound.toLong().bytes)) else HeldFrame.Partial(held + 1)
        },
        unframed = { HeldFrame.Refused(QuicFrameFailure.Unframed) },
    )
}

/**
 * Decodes the first [size] of [bytes] in place, shown to [decoder] up to the frame's end, moves [bytes] past them and
 * answers the value. What [decoder] throws is a [QuicFrameFailure.Rejected] handed to [refused].
 */
internal inline fun <T> decodeHeld(
    decoder: Decoder<T>,
    bytes: ReadBuffer,
    size: Int,
    refused: (QuicFrameFailure) -> Nothing,
): T {
    val start = bytes.position()
    val limit = bytes.limit()
    bytes.setLimit(start + size)
    val value =
        userCode(failed = { rejected ->
            bytes.setLimit(limit)
            bytes.position(start + size)
            refused(QuicFrameFailure.Rejected(rejected))
        }) { decoder.decode(bytes, DecodeContext.Empty) }
    bytes.setLimit(limit)
    bytes.position(start + size)
    return value
}

/** Whether a stream's frame slot is made: a stream that never receives a frame makes none. */
internal sealed interface FrameHolder {
    data object Unmade : FrameHolder

    class Made :
        FrameSlot(),
        FrameHolder
}

/** The stream's frame slot, made by [made] for its first frame. */
internal inline fun FrameHolder.made(made: (FrameHolder.Made) -> Unit): FrameSlot =
    when (this) {
        is FrameHolder.Made -> this
        is FrameHolder.Unmade -> FrameHolder.Made().also(made)
    }

/** What a receive answers when the stream gave no bytes: an end inside a frame of [held] bytes is a truncated frame. */
internal fun frameless(
    why: ScopedRead.NoData,
    held: Int,
): ScopedRead.NoData =
    when (why) {
        is ScopedRead.End.PeerFinished -> if (held > 0) ScopedRead.Broken(QuicFrameFailure.Truncated(held.toLong().bytes)) else why
        is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded, is ScopedRead.DeadlinePassed, is ScopedRead.Broken -> why
    }

/** The bytes a receive holds, as the [StreamProcessor] a [FrameDetector] peeks; reads move [bytes]. */
internal class HeldBytes(
    private val bytes: ReadBuffer,
) : StreamProcessor {
    // Frame detection only peeks: a receive's held bytes take no more through the detector.
    override fun append(segments: ByteSegments) = Unit

    override fun available(): Int = bytes.remaining()

    override fun peekByte(offset: Int): Byte = bytes[bytes.position() + offset]

    override fun peekShort(offset: Int): Short = bytes.getShort(bytes.position() + offset)

    override fun peekInt(offset: Int): Int = bytes.getInt(bytes.position() + offset)

    override fun peekLong(offset: Int): Long = bytes.getLong(bytes.position() + offset)

    override fun peekBuffer(
        offset: Int,
        maxBytes: Int,
    ): ReadBuffer {
        val at = offset.coerceIn(0, bytes.remaining())
        return bytes.slice(bytes.position() + at, minOf(maxBytes, bytes.remaining() - at))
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

    // Frame detection only peeks: nothing is taken out of a receive's held bytes as owned segments.
    // Frame detection only peeks; a read of segments here lends the bytes, which stay the receive's.
    override fun readSegments(size: Int): ByteSegments = foreignByteSegments(listOf(readBuffer(size))) {}

    override fun <T> readBufferScoped(
        size: Int,
        block: ReadBuffer.() -> T,
    ): T = bytes.readBytes(size).block()

    override fun skip(count: Int) = bytes.position(bytes.position() + count)

    override fun release() = Unit

    private companion object {
        /** What the framework's [StreamProcessor.peekMismatch] answers when the pattern matches: no index. */
        const val MATCHED = -(1)
        const val BYTE_MASK = 0xFF
    }
}
