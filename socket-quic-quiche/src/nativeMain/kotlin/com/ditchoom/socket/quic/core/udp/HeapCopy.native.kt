package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.UnsafeMemory

internal actual fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
) = UnsafeMemory.copyMemoryFromArray(heap.backingArray, at, to, length)
