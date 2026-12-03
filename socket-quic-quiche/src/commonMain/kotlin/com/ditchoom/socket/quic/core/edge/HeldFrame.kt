package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.quic.QuicFrameFailure
import com.ditchoom.socket.quic.ScopedRead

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
 * over [bound] is refused as soon as it can be read. What [framing] throws refuses the frame too.
 */
internal fun heldFrame(
    bytes: ReadBuffer,
    framing: FrameDetector,
    bound: Int,
): HeldFrame {
    val held = bytes.remaining()
    val peek =
        try {
            framing.peekFrameSize(HeldBytes(bytes))
        } catch (rejected: Exception) {
            return HeldFrame.Refused(QuicFrameFailure.Rejected(rejected))
        }
    return when (peek) {
        is PeekResult.Complete ->
            when {
                peek.bytes > bound -> HeldFrame.Refused(QuicFrameFailure.Oversized(peek.bytes.toLong(), bound.toLong()))
                peek.bytes > held -> HeldFrame.Partial(peek.bytes)
                else -> HeldFrame.Whole(peek.bytes)
            }
        is PeekResult.NeedsMoreData ->
            if (held >= bound) HeldFrame.Refused(QuicFrameFailure.Unsized(bound.toLong())) else HeldFrame.Partial(held + 1)
        is PeekResult.NoFraming -> HeldFrame.Refused(QuicFrameFailure.Unframed)
    }
}

/** What a receive answers when the stream gave no bytes: an end inside a frame of [held] bytes is a truncated frame. */
internal fun frameless(
    why: ScopedRead.NoData,
    held: Int,
): ScopedRead.NoData =
    when (why) {
        is ScopedRead.End.PeerFinished -> if (held > 0) ScopedRead.Broken(QuicFrameFailure.Truncated(held.toLong())) else why
        is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded, is ScopedRead.DeadlinePassed, is ScopedRead.Broken -> why
    }

/** The bytes a receive holds, as the [StreamProcessor] a [FrameDetector] peeks; reads move [bytes]. */
internal class HeldBytes(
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
