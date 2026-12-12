package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer

/**
 * A writer-only view of one piece of our memory: the same bytes as its owner, whose first byte is at [base], with a
 * position of its own that only the memory's one writer moves. ART has no array-to-address Unsafe copy; the view's bulk
 * write is a memcpy.
 */
internal actual class HeapInto(
    private val view: PlatformBuffer,
    private val base: Long,
) {
    fun copy(
        heap: ManagedMemoryAccess,
        at: Int,
        to: Long,
        length: Int,
    ) {
        view.position((to - base).toInt())
        // The caller's own array, read by WriteBuffer.writeBytes (ByteBuffer.put of an array into direct memory).
        @Suppress("NoByteArrayInProd")
        val array = heap.backingArray
        view.writeBytes(array, at, length)
    }
}

/** The view spans all of [owner], which nobody else holds yet, so its position and limit are set here first. */
internal actual fun heapIntoOf(
    owner: PlatformBuffer,
    base: Long,
): HeapInto {
    owner.position(0)
    owner.setLimit(owner.capacity)
    return HeapInto(owner.slice(owner.byteOrder), base)
}

internal actual fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
    into: HeapInto,
) = into.copy(heap, at, to, length)

/** [owner]'s bulk write of the caller's array at [into], through the position set here: a memcpy, as [HeapInto.copy] is. */
internal actual fun copyHeapToOwned(
    heap: ManagedMemoryAccess,
    at: Int,
    owner: PlatformBuffer,
    into: Int,
    length: Int,
) {
    owner.position(into)
    // The caller's own array, read by WriteBuffer.writeBytes (ByteBuffer.put of an array into direct memory).
    @Suppress("NoByteArrayInProd")
    val array = heap.backingArray
    owner.writeBytes(array, at, length)
}
