package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.keptMemory
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.quic.quiche.core.stream.ReadChunk

/**
 * Received bytes that wait, after their connection's end, for a read that may never come: a copy of exactly their length in garbage-collected memory
 * ([keptMemory]), so they go when the connection does, whoever closes it or not.
 *
 * A read is lent a copy of the next of them in the connection's own memory, which it may hand on to a write (quiche takes no other), and what it leaves
 * is lent again. The bytes themselves never move. How many are lent follows what the reads use ([ReadChunk]), so a reader that takes them in small steps
 * has copied a few times what it read, not all that is left at each step. One owner at a time.
 */
@CallerSide
internal class Rested private constructor(
    private val bytes: PlatformBuffer,
) {
    private var next = ReadChunk.Max
    private var lent = 0

    val remaining: Int get() = bytes.remaining()

    /** A copy of the next bytes, [need] at least while there are as many, in memory of [factory] that is the reader's to free. */
    fun lend(
        need: Int,
        factory: BufferFactory,
    ): PlatformBuffer {
        val count = minOf(maxOf(next.bytes, need), remaining)
        val into = factory.allocate(maxOf(count, 1).bytes)
        val end = bytes.limit()
        bytes.setLimit(bytes.position() + count)
        into.write(bytes)
        bytes.setLimit(end)
        into.resetForRead()
        lent = count
        return into
    }

    /** The reader left the last [left] of what it was lent. */
    fun back(left: Int) {
        val unused = left.coerceIn(0, lent)
        bytes.position(bytes.position() - unused)
        // A reader that used nothing waits for more in one piece.
        val asked = maxOf(lent, next.bytes)
        next = next.after(asked, if (unused == lent) asked else lent - unused)
        lent = 0
    }

    /** These bytes follow [before], whose reader goes on with them: it is lent as many at a time as it was. */
    fun follows(before: Rested) {
        next = before.next
    }

    /** All that is left, copied into [into]. */
    fun moveTo(into: PlatformBuffer) = into.write(bytes)

    companion object {
        /** A copy of the [length] bytes of [from] that start at [at]; [from] stays its owner's. */
        fun of(
            from: PlatformBuffer,
            at: Int,
            length: Int,
        ): Rested {
            val copy = keptMemory().allocate(maxOf(length, 1).bytes)
            from.setLimit(at + length)
            from.position(at)
            copy.write(from)
            copy.resetForRead()
            return Rested(copy)
        }
    }
}
