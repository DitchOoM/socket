@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The [WriteBuffer] a caller's encoder writes into, over memory the staging pool lent, which holds what an earlier value
 * (another link's) left. Writes go straight to [into]; a byte the encoder never wrote can only come from a seek forward
 * or an absolute set past the furthest byte reached, so that gap is zeroed as it opens and what is sent is the encoder's
 * bytes and zeros. A later value starts over from a reach of zero, so a byte set past where a value ended is never sent.
 */
internal class GapZeroingWriter private constructor() : WriteBuffer {
    private lateinit var into: PlatformBuffer

    /** Every byte below this index is written by the encoder or zeroed; above it, the memory is another value's. */
    private var reach = 0

    override val byteOrder: ByteOrder get() = into.byteOrder

    override fun position(): Int = into.position()

    override fun position(newPosition: Int) {
        val here = into.position()
        if (here > reach) reach = here
        into.position(newPosition)
        zeroUpTo(newPosition)
    }

    override fun limit(): Int = into.limit()

    override fun setLimit(limit: Int) = into.setLimit(limit)

    override fun resetForWrite() {
        // What was written before the rewind is the encoder's own, so a seek over it keeps it.
        val here = into.position()
        if (here > reach) reach = here
        into.resetForWrite()
    }

    override fun writeByte(byte: Byte): WriteBuffer {
        into.writeByte(byte)
        return this
    }

    override fun writeShort(short: Short): WriteBuffer {
        into.writeShort(short)
        return this
    }

    override fun writeInt(int: Int): WriteBuffer {
        into.writeInt(int)
        return this
    }

    override fun writeLong(long: Long): WriteBuffer {
        into.writeLong(long)
        return this
    }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer {
        opens(index, Byte.SIZE_BYTES)
        into[index] = byte
        return this
    }

    override fun set(
        index: Int,
        short: Short,
    ): WriteBuffer {
        opens(index, Short.SIZE_BYTES)
        into[index] = short
        return this
    }

    override fun set(
        index: Int,
        int: Int,
    ): WriteBuffer {
        opens(index, Int.SIZE_BYTES)
        into[index] = int
        return this
    }

    override fun set(
        index: Int,
        long: Long,
    ): WriteBuffer {
        opens(index, Long.SIZE_BYTES)
        into[index] = long
        return this
    }

    // WriteBuffer's bulk write takes the caller's array; nothing here allocates one.
    @Suppress("NoByteArrayInProd")
    override fun writeBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): WriteBuffer {
        into.writeBytes(bytes, offset, length)
        return this
    }

    override fun writeString(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        into.writeString(text, charset)
        return this
    }

    override fun write(buffer: ReadBuffer) = into.write(buffer)

    /** A set of [width] bytes at [index] opens a gap below it when it lies past everything reached. */
    private fun opens(
        index: Int,
        width: Int,
    ) {
        val here = into.position()
        if (here > reach) reach = here
        zeroUpTo(index)
        if (index + width > reach) reach = index + width
    }

    /** Zeros [reach] up to [index] (within the memory), and moves [reach] there. */
    private fun zeroUpTo(index: Int) {
        if (index <= reach) return
        val end = minOf(index, into.capacity)
        var at = reach
        while (at + Long.SIZE_BYTES <= end) {
            into[at] = 0L
            at += Long.SIZE_BYTES
        }
        while (at < end) {
            into[at] = 0.toByte()
            at++
        }
        reach = index
    }

    /** The writer for [buffer] (taken with nothing written): back with [release] when the encode ends. */
    companion object {
        private const val SLOTS = 8
        private val idle = Array(SLOTS) { AtomicReference<GapZeroingWriter?>(null) }

        fun over(buffer: PlatformBuffer): GapZeroingWriter {
            var writer: GapZeroingWriter? = null
            var slot = 0
            while (writer == null && slot < SLOTS) writer = idle[slot++].exchange(null)
            val ready = writer ?: GapZeroingWriter()
            ready.into = buffer
            ready.reach = 0
            return ready
        }

        fun release(writer: GapZeroingWriter) {
            var slot = 0
            while (slot < SLOTS && !idle[slot].compareAndSet(null, writer)) slot++
        }
    }
}
