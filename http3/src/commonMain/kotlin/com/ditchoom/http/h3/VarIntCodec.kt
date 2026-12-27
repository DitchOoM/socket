package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.PeekedInteger
import com.ditchoom.buffer.codec.VariableLengthCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.quic.QuicVarInt

/**
 * The buffer-codec framework's face of [QuicVarInt], which is the one QUIC variable-length integer (RFC 9000 §16) and
 * does all the work here: this object only adapts it to [VariableLengthCodec] so generated codecs can name it.
 *
 * Modeled as a [VariableLengthCodec]<[Long]> so it composes with the
 * buffer-codec framework: HTTP/3 frame messages reference it on their
 * `type`/`length` fields via `@UseCodec(codec = VarIntCodec::class)` — the
 * `VariableLengthCodec` marker is what makes a `@DispatchOn` discriminator
 * wrapping it a *varint* (variable-width) dispatcher — and [frameSize]
 * provides the non-consuming frame-boundary length-peek that streaming frame
 * readers need.
 *
 * The two most significant bits of the first byte encode the total length in
 * bytes; the remaining bits carry the value, big-endian:
 *
 * | 2-bit prefix | total length | usable bits | max value             |
 * |--------------|--------------|-------------|-----------------------|
 * | 0b00         | 1 byte       | 6           | 63                    |
 * | 0b01         | 2 bytes      | 14          | 16383                 |
 * | 0b10         | 4 bytes      | 30          | 1073741823            |
 * | 0b11         | 8 bytes      | 62          | 4611686018427387903   |
 *
 * [encode] always emits the minimal encoding. [decode] accepts any valid
 * encoding, including non-minimal ones — RFC 9000 §16 requires a receiver to
 * decode them (e.g. the two-byte `0x40 0x25` and the one-byte `0x25` both
 * decode to 37).
 *
 * Bytes are assembled one at a time, so the wire form is always big-endian
 * (network order) regardless of the [com.ditchoom.buffer.ByteOrder] of the
 * caller-supplied buffer — a varint must not depend on how the surrounding
 * buffer happened to be allocated.
 */
@ExperimentalHttpApi
@InternalHttpApi
public object VarIntCodec : VariableLengthCodec<Long> {
    /** Largest value representable in a QUIC varint: 2^62 − 1. */
    public const val MAX_VALUE: Long = QuicVarInt.MAX_VALUE

    override fun encodedLength(value: Long): Int = QuicVarInt.encodedSize(value)

    override fun encode(
        buffer: WriteBuffer,
        value: Long,
        context: EncodeContext,
    ): Unit = QuicVarInt.write(buffer, value)

    /** One to eight bytes: the width is in the first byte's prefix. */
    override val wireSize: WireSize = WireSize.between(1.bytes, 8.bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Long = QuicVarInt.read(buffer)

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize {
        if (stream.available() < baseOffset + 1) return FrameSize.NeedsMoreData
        return FrameSize.declared(QuicVarInt.lengthFromFirstByte(stream.peekByte(baseOffset).toInt()), 0L)
    }

    override fun peekInteger(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekedInteger {
        val value = QuicVarInt.peek(baseOffset, stream.available()) { stream.peekByte(it).toInt() }
        return if (value == QuicVarInt.NEEDS_MORE) PeekedInteger.NeedsMoreData else PeekedInteger.of(value)
    }
}
