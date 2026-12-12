package com.ditchoom.quic

import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer

/**
 * The QUIC variable-length integer (RFC 9000 §16), once: HTTP/3 frames, WebTransport capsules and datagrams, and the
 * quiche session-ticket parameters all read and write it through here.
 *
 * The two high bits of the first byte give the total length (1, 2, 4 or 8 bytes); the rest is the value, big-endian, so
 * a varint never depends on the byte order of the buffer it is in. A value is `0..2^62-1` ([MAX_VALUE]); the wire form
 * cannot carry more, so a decoded value is always in range. Non-minimal encodings are accepted on read (§16) and the
 * minimal one is always written.
 *
 * Reading a varint that is not whole yet is not an exception on the hot path: the `peek`/`get` forms return [NEEDS_MORE]
 * (no valid value is negative), so a streaming reader costs nothing to ask. The `read` form throws the buffer's own [BufferUnderflowException], as any read past the end does.
 * Writing a value out of range throws [QuicVarIntOutOfRange]. Domain limits (a Quarter Stream ID is at most 2^60-1, say)
 * stay with the caller, on top of the value this returns.
 */
@InternalQuicApi
object QuicVarInt {
    /** The largest value a varint carries: 2^62 - 1. */
    const val MAX_VALUE: Long = (1L shl 62) - 1

    /** What [get] and [peek] return when the bytes do not hold the whole varint yet. Never a valid value. */
    const val NEEDS_MORE: Long = -1L

    /** The most bytes a varint takes. */
    const val MAX_BYTES: Int = 8

    /** The total bytes (1, 2, 4 or 8) of the varint whose first byte is [firstByte]; only its low 8 bits are looked at. */
    fun lengthFromFirstByte(firstByte: Int): Int = 1 shl ((firstByte and 0xFF) ushr 6)

    /** Whether [value] is one a varint carries. */
    fun isEncodable(value: Long): Boolean = value in 0..MAX_VALUE

    /** The bytes the minimal encoding of [value] takes: 1, 2, 4 or 8. Throws [QuicVarIntOutOfRange] outside `0..MAX_VALUE`. */
    fun encodedSize(value: Long): Int {
        if (value < 0 || value > MAX_VALUE) throw QuicVarIntOutOfRange(value)
        return when {
            value < (1L shl 6) -> 1
            value < (1L shl 14) -> 2
            value < (1L shl 30) -> 4
            else -> 8
        }
    }

    /**
     * The varint at [offset] of any byte source: [available] is how many bytes the source holds from index 0 and [byteAt]
     * reads one (low 8 bits). [NEEDS_MORE] when the varint is not whole within [available]. Inline, so a source costs no
     * object; this is the one decoder, [get], [read] and the byte-array form are this.
     */
    inline fun peek(
        offset: Int,
        available: Int,
        byteAt: (Int) -> Int,
    ): Long {
        if (available <= offset) return NEEDS_MORE
        val first = byteAt(offset) and 0xFF
        val size = lengthFromFirstByte(first)
        if (available - offset < size) return NEEDS_MORE
        var value = (first and 0x3F).toLong()
        for (i in 1 until size) value = (value shl 8) or (byteAt(offset + i).toLong() and 0xFF)
        return value
    }

    /** The varint at absolute [index] of [buffer] (up to its limit), unmoved; [NEEDS_MORE] when not whole. */
    fun get(
        buffer: ReadBuffer,
        index: Int,
    ): Long = peek(index, buffer.limit()) { buffer[it].toInt() }

    /** The varint at [offset] of [bytes] up to [end]; [NEEDS_MORE] when not whole. */
    fun get(
        bytes: ByteArray,
        offset: Int,
        end: Int,
    ): Long = peek(offset, end) { bytes[it].toInt() }

    /** Reads the varint at [buffer]'s position and moves past it. Throws [BufferUnderflowException], leaving [buffer] unmoved, when not whole. */
    fun read(buffer: ReadBuffer): Long {
        val value = get(buffer, buffer.position())
        if (value == NEEDS_MORE) throw BufferUnderflowException("truncated varint: ${buffer.limit() - buffer.position()} bytes left")
        buffer.position(buffer.position() + lengthFromFirstByte(buffer[buffer.position()].toInt()))
        return value
    }

    /** Writes the minimal encoding of [value] at [buffer]'s position. Throws [QuicVarIntOutOfRange] outside `0..MAX_VALUE`, writing nothing. */
    fun write(
        buffer: WriteBuffer,
        value: Long,
    ) {
        when (encodedSize(value)) {
            1 -> buffer.writeByte(value.toByte())
            2 -> {
                buffer.writeByte((0x40 or (value ushr 8).toInt()).toByte())
                buffer.writeByte(value.toByte())
            }
            4 -> {
                buffer.writeByte((0x80 or (value ushr 24).toInt()).toByte())
                buffer.writeByte((value ushr 16).toByte())
                buffer.writeByte((value ushr 8).toByte())
                buffer.writeByte(value.toByte())
            }
            else -> {
                buffer.writeByte((0xc0 or (value ushr 56).toInt()).toByte())
                for (shift in 48 downTo 0 step 8) buffer.writeByte((value ushr shift).toByte())
            }
        }
    }
}

/** A value a QUIC varint cannot carry (negative, or over 2^62 - 1) was asked to be written. */
@InternalQuicApi
class QuicVarIntOutOfRange(
    val value: Long,
) : IllegalArgumentException("varint out of range [0, ${QuicVarInt.MAX_VALUE}]: $value")
