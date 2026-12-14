package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.stream.StreamProcessor

internal fun bytesOf(text: String): PlatformBuffer =
    BufferFactory.managed().allocate(text.length.bytes).also {
        for (c in text) it.writeByte(c.code.toByte())
        it.resetForRead()
    }

/** Text behind its length in two bytes. */
internal object TextCodec : Codec<String>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        buffer.writeShort(value.length.toShort())
        for (c in value) buffer.writeByte(c.code.toByte())
    }

    override fun wireSize(
        value: String,
        context: EncodeContext,
    ): WireSize = WireSize.exact((2 + value.length).bytes)

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 2) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (2 + (stream.peekShort(baseOffset).toInt() and 0xFFFF)).toLong())
        }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): String {
        val length = buffer.readShort().toInt() and 0xFFFF
        val text = buffer.readString(length)
        if (text == REFUSED) throw RefusedText()
        return text
    }

    const val REFUSED = "refused"
}

internal class RefusedText : IllegalStateException()

/** [TextCodec]'s frames, decoded to the very buffer the decoder was given: what a lazy view keeps. */
internal object ViewCodec : Codec<ReadBuffer>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value)

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.remaining().bytes)

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = TextCodec.frameSize(stream, baseOffset)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer = buffer
}

internal fun framed(text: String): String = "${(text.length shr 8).toChar()}${(text.length and 0xFF).toChar()}$text"
