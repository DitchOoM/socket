@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.io.Lent
import com.ditchoom.io.pipe.Signal
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/**
 * The content of one answer between its stream and its reader: what the stream lends is copied into chunks of the connection's memory, and
 * the pieces handed on are parts of them. Once the chunks with an unread piece in them come to [most] bytes
 * the stream is read no further ([awaitRoom]), so its window shuts, and it is read on once half of them are back: what is held is [most], and
 * at the most one read of the stream over that. Small pieces share a
 * chunk, each at least [LEAST_PIECE] bytes of it, so many small ones hold no more memory than one large one.
 *
 * [most] is a quarter of the window the stream begins with. QUIC gives a stream new credit when less than half of its window is left, so an
 * answer nobody reads is sent up to that first window and no further.
 *
 * One coroutine takes and waits; pieces are released by any thread.
 */
internal class HeldContent(
    private val memory: BufferFactory,
    streamWindow: ByteCount,
) {
    private val most = (streamWindow.inWholeBytes / 4).coerceAtLeast(1)
    private val chunkBytes = (most / 16).coerceIn(LEAST_CHUNK, MOST_CHUNK).toInt()

    /**
     * It is read on once no more than this is unread: half of [most], and one chunk at the least, as large as the memory made it. A reader
     * keeps the piece it is in while it waits for the next one, for a value that is in both, so one chunk may stay out until more comes.
     */
    private val few = AtomicLong(most / 2)

    /** The bytes of the chunks that hold an unread piece. */
    private val out = AtomicLong(0)
    private val spare = AtomicReference<Spare>(Spare.Nothing)
    private val room = Signal()

    /** The chunk the last piece went into, which may be back since. */
    private var last: Last = Last.Nothing

    private sealed interface Last {
        object Nothing : Last
    }

    /** The chunks that are back and kept for the next pieces, newest first. */
    private sealed interface Spare {
        object Nothing : Spare

        /** No more pieces are taken: a chunk that comes back is freed. */
        object Over : Spare
    }

    /** Copies what [from] lends, or as much of it as one chunk takes, and moves past it. */
    fun take(from: Lent): ByteSegments {
        val before = last
        if (before is Chunk && before.stillOut()) return before.piece(from)
        val chunk = lend()
        last = chunk
        return chunk.piece(from)
    }

    private fun lend(): Chunk {
        while (true) {
            val top = spare.load()
            if (top !is Chunk) break
            // Only this coroutine takes one off, so none can leave and come back meanwhile.
            if (spare.compareAndSet(top, top.below)) return top.lent()
        }
        val made = Chunk(memory.allocate(chunkBytes.bytes))
        // Only this coroutine writes it, before the chunk can come back.
        if (made.size > few.load()) few.store(made.size)
        return made.lent()
    }

    /**
     * Returns at once while there is room for another read of the stream; else waits until half of what is held was read, or [over] is: a
     * connection that ended brings no more than it has, and the call has its end to hear whether its app reads or not.
     */
    suspend fun awaitRoom(over: Job) {
        if (out.load() < most) return
        val told = over.invokeOnCompletion { room.raise() }
        try {
            while (out.load() > few.load() && !over.isCompleted) room.await()
        } finally {
            told.dispose()
        }
    }

    /** No more is taken: what is not held goes back now, and the rest as it is read. */
    fun close() {
        var top = spare.exchange(Spare.Over)
        while (top is Chunk) {
            val below = top.below
            top.free()
            top = below
        }
    }

    private fun back(chunk: Chunk) {
        rest(chunk)
        // After the chunk is there to be taken: whoever finds room finds it.
        if (out.fetchAndAdd(-chunk.size) - chunk.size <= few.load()) room.raise()
    }

    private fun rest(chunk: Chunk) {
        // A stream of small pieces is not kept memory for between two of them.
        if (!chunk.wasFilled()) return chunk.free()
        while (true) {
            val top = spare.load()
            val depth = if (top is Chunk) top.depth + 1 else 1
            if (top === Spare.Over || depth * chunk.size > most / 2) return chunk.free()
            chunk.below = top
            chunk.depth = depth
            if (spare.compareAndSet(top, chunk)) return
        }
    }

    private inner class Chunk(
        private val buffer: PlatformBuffer,
    ) : Last,
        Spare {
        val size = buffer.capacity.toLong()
        var below: Spare = Spare.Nothing
        var depth = 0

        /** How many pieces of it are unread, one more while a piece is made. */
        private val holders = AtomicInt(0)
        private var filled = 0
        private val spareParts = AtomicReference<Part>(NoPart)

        fun lent(): Chunk {
            filled = 0
            holders.store(1)
            out.fetchAndAdd(size).let { }
            return this
        }

        /** Whether it has room and an unread piece; it is then kept from going back until the next [piece] is made. */
        fun stillOut(): Boolean {
            if (filled >= buffer.capacity) return false
            while (true) {
                val now = holders.load()
                if (now == 0) return false
                if (holders.compareAndSet(now, now + 1)) return true
            }
        }

        fun wasFilled(): Boolean = filled >= buffer.capacity / 2

        /** One piece, for the holder that [lent] or [stillOut] counted. */
        fun piece(from: Lent): ByteSegments {
            buffer.resetForWrite()
            buffer.position(filled)
            val length = from.readInto(buffer)
            val part = popPart()
            part.shows(filled, length)
            filled = minOf(filled + maxOf(length, LEAST_PIECE), buffer.capacity)
            return byteSegmentsOfChunk(part)
        }

        private fun popPart(): ChunkPart {
            while (true) {
                val top = spareParts.load()
                if (top !is ChunkPart) return ChunkPart(this, wholeView())
                if (spareParts.compareAndSet(top, top.below)) return top
            }
        }

        private fun wholeView(): PlatformBuffer {
            buffer.position(0)
            buffer.setLimit(buffer.capacity)
            return buffer.slice()
        }

        fun released(part: ChunkPart) {
            while (true) {
                val top = spareParts.load()
                part.below = top
                if (spareParts.compareAndSet(top, part)) break
            }
            if (holders.fetchAndAdd(-1) == 1) back(this)
        }

        /** Nobody holds a piece of it, and none is made any more. */
        fun free() {
            var part = spareParts.load()
            while (part is ChunkPart) {
                part.view.freeNativeMemory()
                part = part.below
            }
            buffer.freeNativeMemory()
        }
    }

    private sealed interface Part

    private object NoPart : Part

    /** One piece, read where it lies in its [chunk]: the segments free it when they are closed or read past, which gives its share back. */
    private class ChunkPart(
        private val chunk: HeldContent.Chunk,
        val view: PlatformBuffer,
    ) : PlatformBuffer by view,
        BufferWrapper,
        Part {
        var below: Part = NoPart

        fun shows(
            at: Int,
            length: Int,
        ) {
            view.setLimit(at + length)
            view.position(at)
        }

        override fun wrapped(): PlatformBuffer = view

        override fun freeNativeMemory() = chunk.released(this)
    }

    private companion object {
        const val LEAST_CHUNK = 1024L
        const val MOST_CHUNK = 16_384L

        /** What a piece is counted as at the least: about what its own object takes. */
        const val LEAST_PIECE = 128
    }
}
