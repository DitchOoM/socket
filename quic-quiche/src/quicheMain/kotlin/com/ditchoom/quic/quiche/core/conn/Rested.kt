package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.keptMemory
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.quic.quiche.core.stream.ReadChunk

/**
 * Received bytes that wait, after their connection's end, for a read that may never come: a copy of exactly their length in garbage-collected memory
 * ([keptMemory]), so they go when the connection does, whoever closes it or not. The bytes themselves never move.
 */
@CallerSide
internal class Rested private constructor(
    private val bytes: PlatformBuffer,
) {
    val remaining: Int get() = bytes.remaining()

    /** A copy of all that is left, in memory of [factory] that is the caller's to free. */
    fun copied(factory: BufferFactory): PlatformBuffer {
        val into = factory.allocate(maxOf(remaining, 1).bytes)
        copyTo(into, remaining)
        into.resetForRead()
        return into
    }

    /** The first [count] of what is left, copied into [into]: they are left all the same. */
    fun copyTo(
        into: PlatformBuffer,
        count: Int,
    ) {
        val from = bytes.position()
        val end = bytes.limit()
        bytes.setLimit(from + count)
        into.write(bytes)
        bytes.setLimit(end)
        bytes.position(from)
    }

    /** The first [count] of what is left are used up. */
    fun skip(count: Int) = bytes.position(bytes.position() + count)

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

/**
 * A stream's [Rested] bytes, in order: in how many pieces they came is nobody's to notice.
 *
 * A read is lent a copy of the next of them in the connection's own memory, which it may hand on to a write (quiche takes no other), and what it leaves
 * is lent again. How many are lent follows what the reads use ([ReadChunk]), so a reader that takes them in small steps has copied a few times what
 * it read, not all that is left at each step. One owner at a time.
 */
@CallerSide
internal class RestedRun {
    private val pieces = ArrayDeque<Rested>()
    private var next = ReadChunk.Max

    /** Twice what a reader was lent and used nothing of: it waits for more in one piece, and is shown all there is after few looks. */
    private var wider = 0
    private var left = 0
    private var lent = 0

    /** The bytes that are neither used nor lent now. */
    val remaining: Int get() = left - lent

    /** [piece] comes after those there are. */
    fun add(piece: Rested) {
        left += piece.remaining
        pieces.addLast(piece)
    }

    /** All of [other], none of it lent, comes after those there are; [other] is empty from here. */
    fun takes(other: RestedRun) {
        pieces.addAll(other.pieces)
        left += other.left
        other.pieces.clear()
        other.left = 0
    }

    /** A copy of the next bytes, [need] at least while there are as many, in memory of [factory] that is the reader's to free, until [back]. */
    fun lend(
        need: Int,
        factory: BufferFactory,
    ): PlatformBuffer {
        val count = minOf(maxOf(next.bytes, need, wider), left)
        val into = factory.allocate(maxOf(count, 1).bytes)
        var missing = count
        for (piece in pieces) {
            if (missing == 0) break
            val here = minOf(piece.remaining, missing)
            piece.copyTo(into, here)
            missing -= here
        }
        into.resetForRead()
        lent = count
        return into
    }

    /** The reader left the last [unread] of what it was lent. */
    fun back(unread: Int) {
        val was = lent
        val unused = unread.coerceIn(0, was)
        if (unused == was) {
            wider = was + minOf(was, left - was)
        } else {
            wider = 0
            next = next.after(maxOf(was, next.bytes), was - unused)
        }
        lent = 0
        use(was - unused)
    }

    private fun use(count: Int) {
        var used = count
        while (used > 0) {
            val piece = pieces.first()
            val here = minOf(piece.remaining, used)
            piece.skip(here)
            used -= here
            if (piece.remaining == 0) pieces.removeFirst()
        }
        left -= count
    }
}
