package com.ditchoom.io.chunk

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ViewWrapper
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi

/**
 * The bytes a lane lends a machine ([com.ditchoom.sansio.Inlet.bytes]), one object for the lane's whole life: [point] aims it
 * at the chunk, [end] closes the call. Reads go straight to the bytes, no check, so a machine that reads in place pays one
 * delegating call and allocates nothing. A [slice] is the one way to make a second view of them, and it is lent as the bytes
 * are: a view of the storage itself (it holds no share of the chunk's run, so one nobody frees holds nothing out of the pool)
 * that is refused once the call that took it ended. [com.ditchoom.sansio.Inlet.keep] is how bytes outlive a call. The lease
 * is taken at the first slice of a call, so a call that slices nothing touches no lease.
 */
@OptIn(InternalIoApi::class, InternalBufferApi::class)
internal class LentBytes(
    private val stripe: Int,
) : ReadBuffer,
    ViewWrapper {
    private lateinit var target: ReadBuffer
    private var lease = NO_LEASE

    /** The bytes themselves, for code that hands them to the platform (zlib, a cipher): it refuses or copies a buffer that hides its memory. */
    override fun viewed(): ReadBuffer = target

    /** Lends [bytes] for the call that follows. */
    fun point(bytes: ReadBuffer) {
        target = bytes
    }

    /** The call is over: every slice taken in it is refused from now on. */
    fun end() {
        val open = lease
        if (open == NO_LEASE) return
        lease = NO_LEASE
        Leases.end(open)
    }

    private fun lent(): Long {
        if (lease == NO_LEASE) lease = Leases.lend(target, stripe)
        return lease
    }

    override val generation: Int get() = target.generation

    override val byteOrder: ByteOrder get() = target.byteOrder

    override fun setLimit(limit: Int) = target.setLimit(limit)

    override fun limit(): Int = target.limit()

    override fun position(): Int = target.position()

    override fun position(newPosition: Int) = target.position(newPosition)

    override fun resetForRead() = target.resetForRead()

    override fun readByte(): Byte = target.readByte()

    override fun get(index: Int): Byte = target[index]

    // A slice of the storage itself: one of a pool's handle would hold the buffer's run out of its pool until freed.
    override fun slice(byteOrder: ByteOrder): ReadBuffer = LentView(lent(), target.unwrapFully().slice(byteOrder))

    override fun slice(
        offset: Int,
        length: Int,
        byteOrder: ByteOrder,
    ): ReadBuffer = LentView(lent(), target.unwrapFully().slice(offset, length, byteOrder))

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readByteArray(size: Int): ByteArray = target.readByteArray(size)

    @Suppress("NoByteArrayInProd") // ReadBuffer's own signature
    override fun readInto(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ) = target.readInto(dst, offset, length)

    override fun readShort(): Short = target.readShort()

    override fun getShort(index: Int): Short = target.getShort(index)

    override fun readInt(): Int = target.readInt()

    override fun getInt(index: Int): Int = target.getInt(index)

    override fun readLong(): Long = target.readLong()

    override fun getLong(index: Int): Long = target.getLong(index)

    override fun indexOf(byte: Byte): Int = target.indexOf(byte)

    override fun getUnchecked(index: Int): Byte = target.getUnchecked(index)

    override fun getLongUnchecked(index: Int): Long = target.getLongUnchecked(index)

    private companion object {
        /** No lease is ever 0: lendings count from one. */
        const val NO_LEASE = 0L
    }
}
