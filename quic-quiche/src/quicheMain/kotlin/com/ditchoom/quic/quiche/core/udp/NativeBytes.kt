package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess

private const val BYTE_MASK = 0xFF

/**
 * Memory that has an address: the only form in which anything below the edge holds wire memory. A batch, a pool
 * slot or the stream layer takes a [NativeBytes], so no I/O implementation can be handed a buffer it would have to
 * cast.
 */
internal class NativeBytes private constructor(
    val address: Long,
    val capacity: Int,
    internal val owner: PlatformBuffer,
    private val ownership: Ownership = Ownership.Owns,
) {
    /** Releases the native memory. The bytes are not used afterwards. A [window] owns none and releases nothing. */
    fun free() =
        when (ownership) {
            Ownership.Owns -> owner.freeNativeMemory()
            Ownership.Window -> Unit
        }

    /**
     * [length] bytes from [offset], as memory of their own for code that reads or writes by address. Freeing this memory
     * frees the window's bytes with it; [owner] is the whole memory's buffer.
     */
    fun window(
        offset: Int,
        length: Int,
    ): NativeBytes = NativeBytes(address + offset, length, owner, Ownership.Window)

    /** Whether this memory is released when freed, or is a window into memory another one owns. */
    private enum class Ownership { Owns, Window }

    /** Copies [length] bytes from [from] at [fromOffset] to this memory at [toOffset]. Allocates nothing. */
    fun copyFrom(
        from: NativeBytes,
        fromOffset: Int,
        toOffset: Int,
        length: Int,
    ) = UnsafeMemory.copyMemory(from.address + fromOffset, address + toOffset, length.toLong())

    /**
     * Copies [length] bytes of [from], from its position on, to this memory at [toOffset], as [copyBuffer] does; [into] is
     * this memory's own, and only its one writer calls this.
     */
    fun copyIn(
        from: ReadBuffer,
        length: Int,
        into: HeapInto,
        toOffset: Int = 0,
    ) = copyBuffer(from, length, address + toOffset, into)

    /** Copies the first [length] bytes to the memory at [address]. Allocates nothing. */
    fun copyOut(
        address: Long,
        length: Int,
    ) = UnsafeMemory.copyMemory(this.address, address, length.toLong())

    /** The byte at [offset], as an unsigned value. */
    fun byteAt(offset: Int): Int = UnsafeMemory.getByte(address + offset).toInt() and BYTE_MASK

    /** Writes the byte [value] at [offset]. */
    fun putByte(
        offset: Int,
        value: Byte,
    ) = UnsafeMemory.putByte(address + offset, value)

    /** The eight bytes at [offset], in native order: a tag, never a number to compute with. */
    fun longAt(offset: Int): Long = UnsafeMemory.getLong(address + offset)

    /** The four bytes at [offset], in native order: a C `int32_t` of a record the native stack shares with `qnet`. */
    fun intAt(offset: Int): Int = UnsafeMemory.getInt(address + offset)

    /** Writes [value] at [offset] in native order, as [intAt] reads it back. */
    fun putInt(
        offset: Int,
        value: Int,
    ) = UnsafeMemory.putInt(address + offset, value)

    /** Writes [value] at [offset] in native order: a native `size_t` or a tag, as [longAt] reads it back. */
    fun putLong(
        offset: Int,
        value: Long,
    ) = UnsafeMemory.putLong(address + offset, value)

    companion object {
        /** Copies [length] bytes from the memory at [from] to the memory at [to]. Allocates nothing. */
        fun copy(
            from: Long,
            to: Long,
            length: Int,
        ) = UnsafeMemory.copyMemory(from, to, length.toLong())

        /**
         * Copies [length] bytes of [from], from its position on, to the memory at [to]: by address, from its heap array
         * through [into] (that memory's own, used by its one writer), or byte by index. [from] is read and never written,
         * so threads may copy one buffer at once. Allocates nothing.
         */
        fun copyBuffer(
            from: ReadBuffer,
            length: Int,
            to: Long,
            into: HeapInto,
        ) {
            val start = from.position()
            addressing(
                from,
                at = { source -> UnsafeMemory.copyMemory(source + start, to, length.toLong()) },
                notAddressable = {
                    when (val heap = from.managedMemoryAccess) {
                        null -> for (i in 0 until length) UnsafeMemory.putByte(to + i, from[start + i])
                        else -> copyHeapToAddress(heap, heap.arrayOffset + start, to, length, into)
                    }
                },
            )
        }

        /**
         * Copies [length] bytes of [from], from its index [start] on, into [owner] at its index [into]; [from] is read in
         * place and never moved. [owner]'s position is no input: it is set to the end of the copy, [into] + [length], on
         * every platform. [owner] is memory whose one writer is the caller, so it is its own writer-only view for heap
         * bytes. Returns false, writing nothing, when [owner] has no address. Allocates nothing.
         */
        fun copyBufferOwned(
            from: ReadBuffer,
            start: Int,
            length: Int,
            owner: PlatformBuffer,
            into: Int,
        ): Boolean {
            val access = owner.nativeMemoryAccess ?: return false
            val to = access.nativeAddress.toLong() + into
            addressing(
                from,
                at = { source -> UnsafeMemory.copyMemory(source + start, to, length.toLong()) },
                notAddressable = {
                    when (val heap = from.managedMemoryAccess) {
                        null -> for (i in 0 until length) UnsafeMemory.putByte(to + i, from[start + i])
                        else -> copyHeapToOwned(heap, heap.arrayOffset + start, owner, into, length)
                    }
                },
            )
            owner.position(into + length)
            return true
        }

        /** Reads [buffer]'s address once, here; a buffer without one is [Addressed.NotAddressable]. */
        fun of(buffer: PlatformBuffer): Addressed {
            val access = buffer.nativeMemoryAccess
            return if (access == null) {
                Addressed.NotAddressable
            } else {
                Addressed.Native(NativeBytes(access.nativeAddress.toLong(), buffer.capacity, buffer))
            }
        }

        /** Answers [at] with [buffer]'s address, or [notAddressable]; allocates nothing, for a buffer used once. */
        inline fun <R> addressing(
            buffer: ReadBuffer,
            at: (address: Long) -> R,
            notAddressable: () -> R,
        ): R {
            val access = buffer.nativeMemoryAccess
            return if (access == null) notAddressable() else at(access.nativeAddress.toLong())
        }

        /** The address of the first byte of a caller's [buffer], read here and nowhere else. */
        fun addressOf(buffer: ReadBuffer): ReadAddress {
            val access = buffer.nativeMemoryAccess
            return if (access == null) ReadAddress.NotAddressable else ReadAddress.At(access.nativeAddress.toLong())
        }
    }
}

/** Where a caller's buffer lives, when quiche can read it in place. */
internal sealed interface ReadAddress {
    class At(
        val address: Long,
    ) : ReadAddress

    data object NotAddressable : ReadAddress
}

/** Whether a buffer can be used as wire memory. */
internal sealed interface Addressed {
    class Native(
        val bytes: NativeBytes,
    ) : Addressed

    /** Heap or otherwise unaddressable memory: a factory that makes it cannot carry a connection. */
    data object NotAddressable : Addressed
}
