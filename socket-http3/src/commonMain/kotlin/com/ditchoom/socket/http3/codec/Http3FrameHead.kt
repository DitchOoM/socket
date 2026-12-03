package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.stream.StreamProcessor

/** The most bytes a frame, or a QPACK instruction, is received in: one piece of the stream's own buffer. */
internal const val MAX_RECEIVED_FRAME_BYTES: Int = 16 * 1024 * 1024 - 1

/** What precedes every HTTP/3 frame's payload (RFC 9114 §7.1): its [type], the payload's [length], and the [headerBytes] both took. */
internal class Http3FrameHeadValue(
    val type: Long,
    val length: Long,
    val headerBytes: Int,
)

/** An HTTP/3 frame's head alone, received as a frame of its own: the payload after it stays with the stream. */
internal object Http3FrameHead : Decoder<Http3FrameHeadValue>, FrameDetector {
    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult = headSize(stream.available() - baseOffset) { stream.peekByte(baseOffset + it).toInt() and 0xFF }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Http3FrameHeadValue {
        val start = buffer.position()
        val type = VarIntCodec.decode(buffer, context)
        val length = VarIntCodec.decode(buffer, context)
        return Http3FrameHeadValue(type, length, buffer.position() - start)
    }
}

/** The size of the frame head in the first [available] bytes, as [byteAt] shows them: whole, or more needed. */
internal inline fun headSize(
    available: Int,
    byteAt: (Int) -> Int,
): PeekResult {
    if (available <= 0) return PeekResult.NeedsMoreData
    val typeBytes = VarIntCodec.lengthFromPrefix(byteAt(0))
    if (available <= typeBytes) return PeekResult.NeedsMoreData
    val headerBytes = typeBytes + VarIntCodec.lengthFromPrefix(byteAt(typeBytes))
    return if (available < headerBytes) PeekResult.NeedsMoreData else PeekResult.Complete(headerBytes)
}

/** The QUIC varint of [size] bytes at [index], as [byteAt] shows them. */
internal inline fun varIntAt(
    index: Int,
    size: Int,
    byteAt: (Int) -> Int,
): Long {
    var value = (byteAt(index) and 0x3F).toLong()
    for (i in 1 until size) value = (value shl 8) or byteAt(index + i).toLong()
    return value
}
