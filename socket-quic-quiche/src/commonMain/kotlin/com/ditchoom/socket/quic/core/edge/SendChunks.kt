@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.core.observe.Queue
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [SendChunks.enter] found: the side is inside, or the queue is closed and the side must not touch it. */
internal enum class GateEntry { In, Closed }

/** What a side leaving, or the close, owes: nothing, or freeing the queue's chunks, which falls to exactly one of them. */
internal enum class GateExit { Stay, FreeNow }

/** Whether bytes may still join a chunk: the queue's own chunk, or one value's own chunk. */
internal enum class ChunkKind { Copies, Own }

/**
 * A stream's send queue as chunks of memory in order: chunks sealed whole, and the queue's own chunk that copied
 * bytes join while it is the last. One sender and the loop: the sender owns the tail, the loop the head, and each
 * [enter]s before it touches a chunk. The chunks go back once, by whichever of the [close] and the last side to leave
 * after it comes last; before that, the loop frees each chunk once quiche took all of it and nothing more can join it.
 * Lock-free: every shared word is one slot of an atomic array, changed by store or compare-and-set.
 *
 * Counts are of bytes since the stream began. A chunk's bytes are its own [position, limit) once sealed or handed
 * over; the open chunk's run from zero to the tail, its position being the sender's write offset. Only a queued place
 * is read: one off the queue still names its last chunk, already back in the pool, or the chunk that grew the array.
 */
@Queue
internal abstract class SendChunks {
    private val words = AtomicLongArray(WORDS)

    /** The slots, from none: a stream that never sends takes none, and one that does grows them by doubling from one. */
    private val slots = AtomicReference(NO_SLOTS)

    /** Loop only: the count of the head chunk's first byte. */
    private var headStart = 0L

    /** The chunk goes back to the pool it was lent from. */
    protected abstract fun free(chunk: PlatformBuffer)

    /** The address of the chunk's memory, at index zero. */
    protected abstract fun addressOf(chunk: PlatformBuffer): Long

    // ---- the gate ----

    fun enter(side: Long): GateEntry {
        while (true) {
            val now = words.loadAt(GATE)
            if ((now and CLOSED) != 0L) return GateEntry.Closed
            if (words.compareAndSetAt(GATE, now, now or side)) return GateEntry.In
        }
    }

    fun leave(side: Long): GateExit {
        while (true) {
            val now = words.loadAt(GATE)
            val left = now and side.inv()
            val owes = (left and CLOSED) != 0L && (left and INSIDE) == 0L
            if (words.compareAndSetAt(GATE, now, if (owes) left or FREED else left)) return if (owes) GateExit.FreeNow else GateExit.Stay
        }
    }

    fun close(): GateExit {
        while (true) {
            val now = words.loadAt(GATE)
            if ((now and CLOSED) != 0L) return GateExit.Stay
            val owes = (now and INSIDE) == 0L
            if (words.compareAndSetAt(GATE, now, if (owes) now or CLOSED or FREED else now or CLOSED)) {
                return if (owes) GateExit.FreeNow else GateExit.Stay
            }
        }
    }

    // ---- the feed ----

    /** Moves the stream's feed from idle to scheduled: [StateMove.Moved] when this call did, so it hands the feed to the loop. */
    fun scheduleFeed(): StateMove {
        while (true) {
            val now = words.loadAt(GATE)
            if ((now and FEED) != 0L) return StateMove.Stayed
            if (words.compareAndSetAt(GATE, now, now or FEED)) return StateMove.Moved
        }
    }

    /** The loop picked the feed up: a later send schedules it again. */
    fun feedIdle() {
        while (true) {
            val now = words.loadAt(GATE)
            if (words.compareAndSetAt(GATE, now, now and FEED.inv())) return
        }
    }

    /** Whether the feed is scheduled now, read for a failure's report only. */
    fun feedNow(): String = if ((words.loadAt(GATE) and FEED) != 0L) "scheduled" else "idle"

    // ---- the sender ----

    /** The bytes queued and not yet taken by quiche. */
    fun queued(): Int = (words.loadAt(TAIL) - words.loadAt(HEAD)).toInt()

    /** The chunks the queue has room for. */
    fun slotsFree(): Int = SEND_SLOTS - (words.loadAt(SLOT_TAIL) - words.loadAt(SLOT_HEAD)).toInt()

    /** The count the next queued byte gets. */
    fun tailCount(): Long = words.loadAt(TAIL)

    /** The bytes copies may still add to the queue's own chunk: zero when the last chunk is not one. */
    fun openRoom(): Int = if (words.loadAt(OPEN) == NONE_OPEN) 0 else openChunk().let { it.limit() - it.position() }

    /** The queue's own chunk copies join, its position the write offset; [openRoom] said it has room. */
    fun openChunk(): PlatformBuffer = chunkAt(words.loadAt(OPEN) - 1)

    private fun chunkAt(slot: Long): PlatformBuffer = slots.load().let { it[(slot % it.size).toInt()] }

    /**
     * Queues [length] bytes of [chunk] as the last slot, sealing the open chunk before it; [kind] says whether copied
     * bytes may join it. The caller made sure a slot is free.
     */
    fun publish(
        chunk: PlatformBuffer,
        length: Int,
        kind: ChunkKind,
    ) {
        val slot = words.loadAt(SLOT_TAIL)
        if (words.loadAt(OPEN) != NONE_OPEN) seal(openChunk())
        val into = room(slot, chunk)
        val at = (slot % into.size).toInt()
        into[at] = chunk
        // Set before the slot is published: a loop that sees the slot must not free a chunk copies still join.
        words.storeAt(
            OPEN,
            when (kind) {
                ChunkKind.Copies -> slot + 1
                ChunkKind.Own -> NONE_OPEN
            },
        )
        words.storeAt(SLOT_TAIL, slot + 1)
        words.storeAt(TAIL, words.loadAt(TAIL) + length)
    }

    /** Publishes [length] more bytes copied into the open chunk. */
    fun extend(length: Int) = words.storeAt(TAIL, words.loadAt(TAIL) + length)

    /**
     * The array that holds [slot]: the one in use, or one twice its size with the queued chunks at their new places. Only
     * the sender grows it; a loop that read the old one reads the same chunks there.
     */
    private fun room(
        slot: Long,
        chunk: PlatformBuffer,
    ): Array<PlatformBuffer> {
        val now = slots.load()
        if (slot - words.loadAt(SLOT_HEAD) < now.size) return now
        val grown = Array(maxOf(now.size * 2, 1)) { chunk }
        for (s in words.loadAt(SLOT_HEAD) until slot) grown[(s % grown.size).toInt()] = now[(s % now.size).toInt()]
        slots.store(grown)
        return grown
    }

    // ---- the loop ----

    /** The bytes quiche took so far. */
    fun headCount(): Long = words.loadAt(HEAD)

    /** The queue's counts now, read for a failure's report only. */
    internal fun counts(): String =
        "bytes queued ${words.loadAt(TAIL)}, taken ${words.loadAt(HEAD)}, head chunk from $headStart; chunks " +
            "queued ${words.loadAt(SLOT_TAIL)}, freed ${words.loadAt(SLOT_HEAD)}, open+1 ${words.loadAt(OPEN)}, gate ${words.loadAt(GATE)}"

    /**
     * Frees the chunks quiche took all of that nothing more can join, then answers the head chunk's bytes from the head.
     * Only the open chunk ends at the tail, which may not count a new slot yet; any other ends at its own length. Native
     * code reads the answer from the chunk's memory, so an answer that would pass the chunk's end raises
     * [SendPastChunkEnd] instead.
     */
    fun waiting(): Int {
        // The tail before the slots, and the slots before the array: a tail that counts a chunk's bytes comes with its slot.
        val queued = words.loadAt(TAIL)
        val tail = words.loadAt(SLOT_TAIL)
        val sent = words.loadAt(HEAD)
        var first = words.loadAt(SLOT_HEAD)
        while (first < tail) {
            val chunk = chunkAt(first)
            val open = words.loadAt(OPEN) == first + 1
            val end = if (open) queued else headStart + lengthOf(chunk)
            if (sent < end) {
                // The open chunk's bytes run from zero within its capacity; a sealed one's are its [position, limit).
                val from = (if (open) 0 else chunk.position()) + (sent - headStart)
                val bound = if (open) chunk.capacity else chunk.limit()
                if (from + (end - sent) > bound) sendPastChunkEnd(SendPastChunkEnd(first, from, end - sent, bound, queued, sent, headStart))
                return (end - sent).toInt()
            }
            if (open) return 0
            free(drop(first))
            headStart = end
            first++
            words.storeAt(SLOT_HEAD, first)
        }
        return 0
    }

    /** The address of the head byte; [waiting] answered more than zero. */
    fun headAddress(): Long {
        val first = words.loadAt(SLOT_HEAD)
        val chunk = chunkAt(first)
        val start = if (words.loadAt(OPEN) == first + 1) 0 else chunk.position()
        return addressOf(chunk) + start + (words.loadAt(HEAD) - headStart)
    }

    /** quiche took [length] bytes from the head. */
    fun took(length: Int) = words.storeAt(HEAD, words.loadAt(HEAD) + length)

    /** [side] leaves; the last to leave after the close returns the queue's chunks to the pool. */
    fun leaveFreeing(side: Long) =
        when (leave(side)) {
            GateExit.FreeNow -> freeAll()
            GateExit.Stay -> Unit
        }

    /** Nothing more is queued: the chunks go back to the pool now, or when the side inside leaves. */
    fun closeFreeing() =
        when (close()) {
            GateExit.FreeNow -> freeAll()
            GateExit.Stay -> Unit
        }

    /** Whoever the gate chose, with nobody inside: every chunk still queued goes back, once. */
    fun freeAll() {
        var first = words.loadAt(SLOT_HEAD)
        val tail = words.loadAt(SLOT_TAIL)
        while (first < tail) free(drop(first++))
        words.storeAt(SLOT_HEAD, first)
        words.storeAt(OPEN, NONE_OPEN)
    }

    /** A sealed chunk's byte count. */
    private fun lengthOf(chunk: PlatformBuffer): Int = chunk.limit() - chunk.position()

    /** The open chunk takes no more copies: its bytes become its [position, limit), from zero. */
    private fun seal(chunk: PlatformBuffer) {
        chunk.setLimit(chunk.position())
        chunk.position(0)
    }

    /** Takes the chunk at queued [slot] off the queue; its place is not read again until a chunk is queued there. */
    private fun drop(slot: Long): PlatformBuffer = chunkAt(slot)

    companion object {
        const val SENDER = 1L
        const val LOOP = 2L
        private const val INSIDE = SENDER or LOOP
        private const val CLOSED = 4L

        /** The OPEN word holds the open chunk's slot plus one, so its initial zero is "none open". */
        private const val NONE_OPEN = 0L
        private const val FREED = 8L

        /** The gate word's bit for the stream's feed: handed to the loop and not yet picked up. */
        private const val FEED = 16L

        private const val TAIL = 0
        private const val HEAD = 1
        private const val SLOT_TAIL = 2
        private const val SLOT_HEAD = 3
        private const val OPEN = 4
        private const val GATE = 5
        private const val WORDS = 6
    }
}

/** The slots of a queue that never queued a chunk: none, shared, never written. */
private val NO_SLOTS: Array<PlatformBuffer> = arrayOf()
