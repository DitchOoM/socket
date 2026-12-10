package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor

internal fun bytesOf(text: String): PlatformBuffer =
    BufferFactory.Default.allocate(text.length).also {
        for (c in text) it.writeByte(c.code.toByte())
        it.resetForRead()
    }

/** Text behind its length in two bytes. */
internal object TextCodec : Codec<String> {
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
    ): WireSize = WireSize.exact(2 + value.length)

    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult =
        if (stream.available() < baseOffset + 2) {
            PeekResult.NeedsMoreData
        } else {
            PeekResult.Complete(2 + (stream.peekShort(baseOffset).toInt() and 0xFFFF))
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
internal object ViewCodec : Codec<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value)

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.remaining())

    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult = TextCodec.peekFrameSize(stream, baseOffset)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer = buffer
}

internal fun framed(text: String): String = "${(text.length shr 8).toChar()}${(text.length and 0xFF).toChar()}$text"
