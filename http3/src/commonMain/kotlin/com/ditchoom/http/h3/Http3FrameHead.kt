package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.quic.QuicVarInt

/** The most bytes a frame, or a QPACK instruction, is received in: one piece of the stream's own buffer. */
@ExperimentalHttpApi
@InternalHttpApi
public const val MAX_RECEIVED_FRAME_BYTES: Int = 16 * 1024 * 1024 - 1

/** What precedes every HTTP/3 frame's payload (RFC 9114 §7.1): its [type], the payload's [length], and the [headerBytes] both took. */
@ExperimentalHttpApi
@InternalHttpApi
public class Http3FrameHeadValue(
    public val type: Long,
    public val length: ByteCount,
    public val headerBytes: ByteCount,
)

/** An HTTP/3 frame's head alone, received as a frame of its own: the payload after it stays with the stream. */
@ExperimentalHttpApi
@InternalHttpApi
public object Http3FrameHead : Decoder<Http3FrameHeadValue>, FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = headSize(stream.available() - baseOffset) { stream.peekByte(baseOffset + it).toInt() and 0xFF }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Http3FrameHeadValue {
        val start = buffer.position()
        val type = VarIntCodec.decode(buffer, context)
        val length = VarIntCodec.decode(buffer, context)
        return Http3FrameHeadValue(type, length.bytes, (buffer.position() - start).bytes)
    }
}

/** The size of the frame head in the first [available] bytes, as [byteAt] shows them: whole, or more needed. */
@ExperimentalHttpApi
@InternalHttpApi
public inline fun headSize(
    available: Int,
    byteAt: (Int) -> Int,
): FrameSize {
    if (available <= 0) return FrameSize.NeedsMoreData
    val typeBytes = QuicVarInt.lengthFromFirstByte(byteAt(0))
    if (available <= typeBytes) return FrameSize.NeedsMoreData
    val headerBytes = typeBytes + QuicVarInt.lengthFromFirstByte(byteAt(typeBytes))
    return if (available < headerBytes) FrameSize.NeedsMoreData else FrameSize.declared(headerBytes, 0L)
}
