package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.ReadBuffer

/**
 * [inner] seen through [ReadBuffer] alone, counting the bytes the reader looks at: a read of one byte is one, of a short two,
 * of a long eight; a search for a byte is the bytes it passes; a bulk read, compare or mismatch is the bytes it covers. A
 * slice is not counted (what is read through it is not seen here). The count is the same on every platform, and a parser that
 * remembers where its scan stopped looks at each byte of a line once however the line is cut, where one that starts every
 * arrival over looks at the whole line again each time. It hides its memory, since what the platform reads there is not seen here: a
 * machine that hands its input to native code (an inflater) is refused it, and is metered as shown instead.
 */
public class ExaminedBuffer(
    private val inner: ReadBuffer,
) : ReadBuffer by inner {
    /** Bytes looked at since the last [take]. */
    public var examined: Long = 0
        private set

    /** The bytes examined since the last call, and zero again. */
    public fun take(): Long {
        val n = examined
        examined = 0
        return n
    }

    override fun readByte(): Byte {
        examined += 1
        return inner.readByte()
    }

    override fun get(index: Int): Byte {
        examined += 1
        return inner.get(index)
    }

    override fun getUnchecked(index: Int): Byte {
        examined += 1
        return inner.getUnchecked(index)
    }

    override fun getLongUnchecked(index: Int): Long {
        examined += 8
        return inner.getLongUnchecked(index)
    }

    @Suppress("NoByteArrayInProd") // ReadBuffer.readByteArray's own signature: this counts a read, it allocates nothing of its own
    override fun readByteArray(size: Int): ByteArray {
        examined += size
        return inner.readByteArray(size)
    }

    @Suppress("NoByteArrayInProd") // ReadBuffer.readInto's own signature: the caller's array, counted
    override fun readInto(
        dest: ByteArray,
        offset: Int,
        length: Int,
    ) {
        examined += length
        inner.readInto(dest, offset, length)
    }

    override fun readShort(): Short {
        examined += 2
        return inner.readShort()
    }

    override fun getShort(index: Int): Short {
        examined += 2
        return inner.getShort(index)
    }

    override fun readInt(): Int {
        examined += 4
        return inner.readInt()
    }

    override fun getInt(index: Int): Int {
        examined += 4
        return inner.getInt(index)
    }

    override fun readFloat(): Float {
        examined += 4
        return inner.readFloat()
    }

    override fun getFloat(index: Int): Float {
        examined += 4
        return inner.getFloat(index)
    }

    override fun readLong(): Long {
        examined += 8
        return inner.readLong()
    }

    override fun getLong(index: Int): Long {
        examined += 8
        return inner.getLong(index)
    }

    override fun readDouble(): Double {
        examined += 8
        return inner.readDouble()
    }

    override fun getDouble(index: Int): Double {
        examined += 8
        return inner.getDouble(index)
    }

    override fun contentEquals(other: ReadBuffer): Boolean {
        examined += inner.remaining()
        return inner.contentEquals(other)
    }

    override fun mismatch(other: ReadBuffer): Int {
        examined += minOf(inner.remaining(), other.remaining())
        return inner.mismatch(other)
    }

    override fun indexOf(byte: Byte): Int {
        val at = inner.indexOf(byte)
        examined += if (at < 0) inner.remaining() else at + 1
        return at
    }
}
