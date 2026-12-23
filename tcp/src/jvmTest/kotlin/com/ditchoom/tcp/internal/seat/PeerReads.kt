package com.ditchoom.tcp.internal.seat

import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel

/**
 * Reads exactly [bytes] bytes, waiting for those that have not arrived: a flush says that the kernel has the bytes, not that
 * the peer can read them yet. A peer that reads only what is there leaves the late bytes behind; read by the same coroutine
 * that flushes, they pile up until the window closes and the next flush waits for a reader that waits for the flush.
 */
internal fun ReadableByteChannel.takeExactly(
    bytes: Int,
    into: ByteBuffer,
) {
    into.clear().limit(bytes)
    while (into.hasRemaining()) check(read(into) >= 0) { "closed with ${into.remaining()} of $bytes bytes missing" }
}
