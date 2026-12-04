package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3StreamReader
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackInstructionReader
import com.ditchoom.socket.quic.QuicFrameFailure
import com.ditchoom.socket.quic.ScopedRead

// What a receive makes of the bytes a test double holds, as the core's receive does: the doubles that stand for a QUIC
// stream answer QuicReceiveStream.receiveNext with it.

/** Where the bytes at a buffer's position stand against the next frame, as a receive finds it. */
internal sealed interface HeldFrame {
    /** The whole frame is held: [value] is what the decoder made of it, answered as the core answers it. */
    class Whole(
        val value: Any,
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
 * The frame at [bytes]' position as [framing] finds its end, never past [bound], decoded in place by [decoder] when it
 * is whole: [bytes] then moves past it. What [framing] or [decoder] throws refuses the frame, and so does a size under
 * one byte, which no frame has: the core's `heldFrame` and `decodeHeld`, step for step.
 */
internal fun frameAt(
    bytes: ReadBuffer,
    decoder: Decoder<*>,
    framing: FrameDetector,
    bound: Int,
): HeldFrame {
    val held = bytes.remaining()
    val peek =
        try {
            framing.peekFrameSize(HeldView(bytes))
        } catch (e: Exception) {
            return HeldFrame.Refused(QuicFrameFailure.Rejected(e))
        }
    return when (peek) {
        is PeekResult.Complete ->
            when {
                peek.bytes < 1 -> HeldFrame.Refused(QuicFrameFailure.Unframed)
                peek.bytes > bound -> HeldFrame.Refused(QuicFrameFailure.Oversized(peek.bytes.toLong(), bound.toLong()))
                peek.bytes > held -> HeldFrame.Partial(peek.bytes)
                else -> decodedAt(bytes, decoder, peek.bytes)
            }
        PeekResult.NeedsMoreData ->
            if (held >= bound) HeldFrame.Refused(QuicFrameFailure.Unsized(bound.toLong())) else HeldFrame.Partial(held + 1)
        PeekResult.NoFraming -> HeldFrame.Refused(QuicFrameFailure.Unframed)
    }
}

private fun decodedAt(
    bytes: ReadBuffer,
    decoder: Decoder<*>,
    size: Int,
): HeldFrame {
    val start = bytes.position()
    val limit = bytes.limit()
    bytes.setLimit(start + size)
    val value =
        try {
            decoder.decode(bytes, DecodeContext.Empty)
        } catch (e: Exception) {
            bytes.setLimit(limit)
            bytes.position(start)
            return HeldFrame.Refused(QuicFrameFailure.Rejected(e))
        }
    bytes.setLimit(limit)
    bytes.position(start + size)
    return HeldFrame.Whole(if (value == null || value is ScopedRead.NoData || value is ScopedRead<*>) ScopedRead.data(value) else value)
}

/** The bytes from [bytes]' position as the [StreamProcessor] a [FrameDetector] peeks. */
internal class HeldView(
    var bytes: ReadBuffer,
) : StreamProcessor {
    override fun append(chunk: ReadBuffer) = Unit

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
        val view = bytes.slice()
        view.setLimit(at + minOf(maxBytes, bytes.remaining() - at))
        view.position(at)
        return view.slice()
    }

    override fun peekMismatch(pattern: ReadBuffer): Int {
        val common = minOf(pattern.remaining(), available())
        for (i in 0 until common) if (peekByte(i) != pattern[pattern.position() + i]) return i
        return if (available() < pattern.remaining()) available() else -1
    }

    override fun peekMatches(pattern: ReadBuffer): Boolean = peekMismatch(pattern) < 0

    override fun readByte(): Byte = bytes.readByte()

    override fun readUnsignedByte(): Int = bytes.readByte().toInt() and 0xFF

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
}

private val readerPool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)

/** The peer side of a stream, scripted by [double], as the seam's receive-only [H3Stream] a reader reads. */
internal fun h3StreamOver(
    double: ByteStream,
    id: Long = 3,
): H3Stream = H3Stream.incoming(FakeReceive(id, double), readerPool, TransportConfig())

/** A frame reader over [double]'s bytes, through the seam. */
internal fun frameReaderOver(double: ByteStream): Http3StreamReader = Http3StreamReader(h3StreamOver(double))

/** A reader of the peer's QPACK encoder stream over [double]'s bytes, through the seam. */
internal fun encoderInstructionsOver(
    double: ByteStream,
    pool: BufferPool = readerPool,
): QpackInstructionReader<QpackEncoderInstruction> = QpackInstructionReader.encoder(h3StreamOver(double), pool)

/** A reader of the peer's QPACK decoder stream over [double]'s bytes, through the seam. */
internal fun decoderInstructionsOver(double: ByteStream): QpackInstructionReader<QpackDecoderInstruction> =
    QpackInstructionReader.decoder(h3StreamOver(double))
