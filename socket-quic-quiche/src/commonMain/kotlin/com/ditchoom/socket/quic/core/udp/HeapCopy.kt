package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer

/**
 * How a heap array's bytes are copied into one piece of our memory: made once, with the memory, and used only by that
 * memory's one writer.
 */
internal expect class HeapInto

/** The [HeapInto] of [owner]'s memory, whose first byte is at [base]. Made with the memory, before anyone else holds it. */
internal expect fun heapIntoOf(
    owner: PlatformBuffer,
    base: Long,
): HeapInto

/**
 * Copies [length] bytes of [heap]'s array, from [at] on, to the memory at [to], which [into] was made for. Called only
 * by that memory's one writer. Reads the array only; allocates nothing.
 */
internal expect fun copyHeapToAddress(
    heap: ManagedMemoryAccess,
    at: Int,
    to: Long,
    length: Int,
    into: HeapInto,
)
