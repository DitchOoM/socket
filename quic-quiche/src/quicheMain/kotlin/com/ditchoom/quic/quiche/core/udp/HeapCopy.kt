package com.ditchoom.quic.quiche.core.udp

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

/**
 * Copies [length] bytes of [heap]'s array, from [at] on, into [owner] at its index [into]: the one place the bytes go,
 * the same on every platform. [owner]'s position is not an input and is left unspecified (ART writes through it; an
 * address copy does not move it); a caller that needs it sets it after. [owner] is memory whose one writer is the caller,
 * so it is its own writer-only view and nothing is made for it. Reads the array only; allocates nothing.
 */
internal expect fun copyHeapToOwned(
    heap: ManagedMemoryAccess,
    at: Int,
    owner: PlatformBuffer,
    into: Int,
    length: Int,
)
