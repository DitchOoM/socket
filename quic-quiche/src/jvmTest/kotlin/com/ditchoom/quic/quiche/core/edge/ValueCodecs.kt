package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.TextPolicy
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.SizedEncoder

/**
 * A string after its two-byte length. Its size is [WireSize.atLeast(ByteCount.ZERO)]: the encoder writes a placeholder, the text, then
 * seeks back to patch the length in, as a generated codec does.
 */
internal object Framed : Codec<String>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    private const val HEAD = 2
    private const val MASK = 0xFFFF

    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        val start = buffer.position()
        buffer.writeShort(0)
        buffer.writeString(value)
        val end = buffer.position()
        buffer.position(start)
        buffer.writeShort((end - start - HEAD).toShort())
        buffer.position(end)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): String = buffer.readString(buffer.readShort().toInt() and MASK)

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + HEAD) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (HEAD + (stream.peekShort(baseOffset).toInt() and MASK)).toLong())
        }

    /** The bytes [value] is framed as. */
    fun bytesOf(value: String): ByteArray {
        val text = value.encodeToByteArray()
        return byteArrayOf((text.size shr Byte.SIZE_BITS).toByte(), text.size.toByte()) + text
    }
}

/** [Framed] whose codec, not the platform, picks how text a policy refuses is handled: it writes with [policy]. */
internal class FramedWith<W>(
    private val policy: TextPolicy<W, *>,
) : Codec<String> by Framed {
    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        val start = buffer.position()
        buffer.writeShort(0)
        buffer.writeText(value, policy)
        val end = buffer.position()
        buffer.position(start)
        buffer.writeShort((end - start - 2).toShort())
        buffer.position(end)
    }
}

/** [Framed]'s encoding of an ASCII value, its size stated as a plain Int: the text's length after its two-byte prefix. */
internal object SizedFramed : SizedEncoder<String> {
    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) = Framed.encode(buffer, value, context)

    override fun encodedBytes(
        value: String,
        context: EncodeContext,
    ): Int = 2 + value.length
}

/** [size] bytes counting up from zero, their size stated as a plain Int. */
internal class SizedFiller(
    private val size: Int,
) : SizedEncoder<Unit> {
    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) {
        repeat(size) { buffer.writeByte(it.toByte()) }
    }

    override fun encodedBytes(
        value: Unit,
        context: EncodeContext,
    ): Int = size
}

/** [size] bytes counting up from zero, as [wire] states its size. */
internal class Filler(
    private val size: Int,
    private val wire: WireSize = WireSize.exact(size.bytes),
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
    private val wire: WireSize = WireSize.atLeast(ByteCount.ZERO),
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
