package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.PrefixedInteger

/** A call that no prefixed integer fits: a prefix outside 1..8, a negative value, or flags over the prefix bits. A bug of the caller, never wire input. */
internal class PrefixedIntegerRefused(
    val prefixBits: Int,
    val value: Long,
    val flags: Int,
) : IllegalArgumentException()

/**
 * The prefixed integer of QPACK (RFC 9204 §4.1.1): [PrefixedInteger], the one codec HPACK shares, with HTTP/3's largest
 * value and its errors. An integer on the wire that is too large is a [DecodeException], which the QPACK decode boundary
 * maps to QPACK_DECOMPRESSION_FAILED.
 *
 * This is NOT the QUIC variable-length integer ([VarIntCodec]): field lines use this prefix form, frames use varints.
 */
internal object QpackPrefixedInteger {
    /** Largest value [decode] will accept: 2^62 − 1, matching [VarIntCodec.MAX_VALUE]. */
    const val MAX_VALUE: Long = PrefixedInteger.MAX_WIDE

    /**
     * Writes [value] with an [prefixBits]-bit prefix. [firstByteFlags] supplies the high `8 − prefixBits` bits of the first
     * byte and must not overlap the prefix.
     *
     * @throws IllegalArgumentException for an out-of-range prefix, a negative value, or flags that collide with the prefix bits.
     */
    fun encode(
        buffer: WriteBuffer,
        value: Long,
        prefixBits: Int,
        firstByteFlags: Int = 0,
    ) {
        if (prefixBits !in 1..8 || value < 0 || (firstByteFlags and ((1 shl prefixBits) - 1)) != 0) {
            throw PrefixedIntegerRefused(prefixBits, value, firstByteFlags)
        }
        PrefixedInteger.write(value, prefixBits, firstByteFlags, buffer)
    }

    /**
     * Decodes a prefixed integer whose first byte has already been consumed and is passed as [firstByte] — used by
     * representation decoders that inspect the first byte's flag bits before reading the integer.
     */
    fun decodeFromFirstByte(
        buffer: ReadBuffer,
        firstByte: Int,
        prefixBits: Int,
    ): Long {
        if (prefixBits !in 1..8) throw PrefixedIntegerRefused(prefixBits, firstByte.toLong(), 0)
        return PrefixedInteger.scan(
            first = firstByte,
            prefix = prefixBits,
            max = MAX_VALUE,
            octetAt = { buffer.readByte().toInt() and 0xFF },
            done = { value, _ -> value },
            needMore = { throw tooLarge(buffer.position()) }, // unreachable: octetAt reads off the buffer and answers an octet or throws
            tooLarge = { throw tooLarge(buffer.position()) },
        )
    }

    /** Decodes a prefixed integer, reading the first byte from [buffer]. */
    fun decode(
        buffer: ReadBuffer,
        prefixBits: Int,
    ): Long = decodeFromFirstByte(buffer, buffer.readByte().toInt() and 0xFF, prefixBits)

    /** A prefixed integer peeked off a [StreamProcessor]: its on-wire [byteLength] and decoded [value]. */
    data class Peeked(
        val byteLength: Int,
        val value: Long,
    )

    /**
     * Peek the prefixed integer starting at [offset] in [stream] without consuming, or null if not enough bytes are buffered
     * yet (the caller reads more and retries — RFC 9204 instructions are not length-framed, so the reader must discover each
     * one's length this way). Bounded as [decode] is: a value past [MAX_VALUE] throws the same [DecodeException].
     */
    fun peek(
        stream: StreamProcessor,
        offset: Int,
        prefixBits: Int,
    ): Peeked? {
        if (stream.available() < offset + 1) return null
        return PrefixedInteger.scan(
            first = stream.peekByte(offset).toInt() and 0xFF,
            prefix = prefixBits,
            max = MAX_VALUE,
            octetAt = { i -> if (stream.available() < offset + i + 1) -1 else stream.peekByte(offset + i).toInt() and 0xFF },
            done = { value, octets -> Peeked(octets, value) },
            needMore = { null },
            tooLarge = { at -> throw tooLarge(offset + at) },
        )
    }

    /** Number of bytes [encode] emits for [value] with an [prefixBits]-bit prefix. */
    fun encodedLength(
        value: Long,
        prefixBits: Int,
    ): Int = PrefixedInteger.size(value, prefixBits)

    private fun tooLarge(position: Int) =
        DecodeException(
            fieldPath = "QpackPrefixedInteger",
            bufferPosition = position,
            expected = "an integer in 0..$MAX_VALUE",
            actual = "a continuation run exceeding $MAX_VALUE",
        )
}
