package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor

/**
 * A string after its two-byte length. Its size is [WireSize.BackPatch]: the encoder writes a placeholder, the text, then
 * seeks back to patch the length in, as a generated codec does.
 */
internal object Framed : Codec<String> {
    private const val HEAD = 2
    private const val MASK = 0xFFFF

    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        val start = buffer.position()
        buffer.writeShort(0)
        buffer.writeString(value, Charset.UTF8)
        val end = buffer.position()
        buffer.position(start)
        buffer.writeShort((end - start - HEAD).toShort())
        buffer.position(end)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): String = buffer.readString(buffer.readShort().toInt() and MASK, Charset.UTF8)

    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult =
        if (stream.available() < baseOffset + HEAD) {
            PeekResult.NeedsMoreData
        } else {
            PeekResult.Complete(HEAD + (stream.peekShort(baseOffset).toInt() and MASK))
        }

    /** The bytes [value] is framed as. */
    fun bytesOf(value: String): ByteArray {
        val text = value.encodeToByteArray()
        return byteArrayOf((text.size shr Byte.SIZE_BITS).toByte(), text.size.toByte()) + text
    }
}

/** [size] bytes counting up from zero, as [wire] states its size. */
internal class Filler(
    private val size: Int,
    private val wire: WireSize = WireSize.Exact(size),
) : Encoder<Unit> {
    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) {
        repeat(size) { buffer.writeByte(it.toByte()) }
    }

    override fun wireSize(
        value: Unit,
        context: EncodeContext,
    ): WireSize = wire
}

/** An encoder that throws [failure], its own, after writing one byte; its size is [wire]. */
internal class Refusing(
    private val failure: Exception,
    private val wire: WireSize = WireSize.BackPatch,
) : Encoder<Unit> {
    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) {
        buffer.writeByte(1)
        throw failure
    }

    override fun wireSize(
        value: Unit,
        context: EncodeContext,
    ): WireSize = wire
}
