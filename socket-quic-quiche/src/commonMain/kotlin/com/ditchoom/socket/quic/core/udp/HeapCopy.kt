package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess

/** Copies [length] bytes of [heap]'s array, from [at] on, to the memory at [to]. Reads the array only; allocates nothing. */
internal expect fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
)
