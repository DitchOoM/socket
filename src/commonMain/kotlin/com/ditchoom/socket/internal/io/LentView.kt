package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.TextPolicy
import com.ditchoom.buffer.unwrapFully

/**
 * Lent bytes as the [ReadBuffer] a decoder reads: every access, through a slice of it too, checks that [lease] is still
 * open, so a decoded value that kept a view of a frame's bytes is refused once its block ended. One for each frame: a view
 * kept from an earlier frame is told from the frame being read now.
 */
internal class LentView(
    private val lease: Long,
    private val target: ReadBuffer,
) : ReadBuffer {
    private val bytes: ReadBuffer
        get() {
            Leases.check(lease)
            return target
        }

    /** A generated head stamps this and compares it on every later read. */
    override val generation: Int get() = (lease xor (lease ushr Int.SIZE_BITS)).toInt()

    override val byteOrder: ByteOrder get() = target.byteOrder

    override fun setLimit(limit: Int) = bytes.setLimit(limit)

    override fun limit(): Int = bytes.limit()

    override fun position(): Int = bytes.position()

    override fun position(newPosition: Int) = bytes.position(newPosition)

    override fun resetForRead() = bytes.resetForRead()

    override fun readByte(): Byte = bytes.readByte()

    override fun get(index: Int): Byte = bytes[index]

    // A slice of the storage itself: one of a pool's handle would hold the buffer out of its pool until freed.
    override fun slice(byteOrder: ByteOrder): ReadBuffer = LentView(lease, bytes.unwrapFully().slice(byteOrder))

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature; a copy, since an array that aliased the bytes could not be guarded
    override fun readByteArray(size: Int): ByteArray = bytes.copyToByteArray(size)

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readInto(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ) = bytes.readInto(dst, offset, length)

    override fun readShort(): Short = bytes.readShort()

    override fun getShort(index: Int): Short = bytes.getShort(index)

    override fun readInt(): Int = bytes.readInt()

    override fun getInt(index: Int): Int = bytes.getInt(index)

    override fun readLong(): Long = bytes.readLong()

    override fun getLong(index: Int): Long = bytes.getLong(index)

    override fun readString(
        length: Int,
        charset: Charset,
    ): String = bytes.readString(length, charset)

    override fun <D> readText(
        length: Int,
        policy: TextPolicy<*, D>,
    ): D = bytes.readText(length, policy)

    override fun indexOf(byte: Byte): Int = bytes.indexOf(byte)
}
