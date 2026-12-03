package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.UnsafeMemory

// ART has no Unsafe.copyMemory(Object, long, Object, long, long), so an array reaches an address byte by byte.
internal actual fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
) {
    val array = heap.backingArray
    for (i in 0 until length) UnsafeMemory.putByte(to + i, array[at + i])
}
