@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/**
 * The pieces the lane hands a tunnel's reader: one producer (the lane) and one consumer (the reader, one turn at a time), no lock.
 * An entry is the handle of a `ByteSegments` (a plain `Long`), so a piece costs no wrapper and no box; the queue grows in chunks of
 * [CHUNK] entries, and the chunks the consumer finishes go back to the producer for the next growth (up to [SPARES] wait), so a stream
 * that carries piece after piece, with up to about `CHUNK * (SPARES + 1)` pieces waiting at once, allocates nothing once those chunks
 * exist. Deeper than that a chunk is allocated for each [CHUNK] entries more.
 */
@InternalIoApi
class PieceQueue {
    private open class Chunk(
        size: Int,
    ) {
        val handles = LongArray(size)

        // Itself while no chunk follows.
        val next = AtomicReference<Chunk>(this)
    }

    /** No chunk: a spare cell's empty value. */
    private object NoChunk : Chunk(0)

    // The producer's.
    private var tail: Chunk = Chunk(CHUNK)
    private var tailAt = 0
    private var pushedLocal = 0L

    // The consumer's.
    private var head: Chunk = tail
    private var headAt = 0
    private var poppedLocal = 0L
    private val popped = AtomicLong(0)

    /** How many entries the producer published. */
    private val pushed = AtomicLong(0)

    /** The chunk the consumer finished with, for the producer's next one. */
    private val spares = Array(SPARES) { AtomicReference<Chunk>(NoChunk) }

    /** Appends [handle], which is not 0. Producer only. */
    fun push(handle: Long) {
        if (tailAt == CHUNK) {
            val next = takeSpare()
            tail.next.store(next)
            tail = next
            tailAt = 0
        }
        tail.handles[tailAt++] = handle
        pushed.store(++pushedLocal)
    }

    /** The oldest entry, or [NONE] when there is none. Consumer only. */
    fun pop(): Long {
        if (poppedLocal == pushed.load()) return NONE
        if (headAt == CHUNK) {
            val finished = head
            head = finished.next.load()
            headAt = 0
            finished.next.store(finished)
            giveSpare(finished)
        }
        popped.store(++poppedLocal)
        return head.handles[headAt++]
    }

    /** Whether no entry waits, as of now: from any thread. */
    // The producer's: a spare the consumer gave back, or a new chunk.
    private fun takeSpare(): Chunk {
        for (cell in spares) {
            val reused = cell.exchange(NoChunk)
            if (reused !== NoChunk) return reused
        }
        return Chunk(CHUNK)
    }

    // The consumer's: the first empty cell keeps the chunk; with every cell full it is let go.
    private fun giveSpare(chunk: Chunk) {
        for (cell in spares) if (cell.compareAndSet(NoChunk, chunk)) return
    }

    fun isEmptyNow(): Boolean = popped.load() == pushed.load()

    companion object {
        const val NONE = 0L
        private const val CHUNK = 32

        /** How many finished chunks wait for the producer's next growth. */
        private const val SPARES = 4
    }
}
