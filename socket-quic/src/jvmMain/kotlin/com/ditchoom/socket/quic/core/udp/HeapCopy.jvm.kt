package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory

/** An array reaches an address in one Unsafe copy, so no memory needs anything of its own. */
internal actual class HeapInto private constructor() {
    companion object {
        val ByAddress = HeapInto()
    }
}

internal actual fun heapIntoOf(
    owner: PlatformBuffer,
    base: Long,
): HeapInto = HeapInto.ByAddress

internal actual fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
    into: HeapInto,
) = UnsafeMemory.copyMemoryFromArray(heap.backingArray, at, to, length)

internal actual fun copyHeapToOwned(
    heap: ManagedMemoryAccess,
    at: Int,
    owner: PlatformBuffer,
    to: Long,
    length: Int,
) = UnsafeMemory.copyMemoryFromArray(heap.backingArray, at, to, length)
