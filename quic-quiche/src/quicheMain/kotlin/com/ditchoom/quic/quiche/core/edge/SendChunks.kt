@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.Queue
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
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
    /**
     * The shared words: the gate, the one that changes by compare-and-set, is an atomic; the rest have one writer each
     * and are volatile fields. Not an atomic array: on Android's runtime every element access of one goes through a
     * method-handle call that allocates (5.6% of a Pixel's samples in a 64 B round trip).
     */
    private val gate = AtomicLong(0L)

    @Volatile private var tail = 0L

    @Volatile private var head = 0L

    @Volatile private var slotTail = 0L

    @Volatile private var slotHead = 0L

    @Volatile private var open = NONE_OPEN

    /** The slots, from none: a stream that never sends takes none, and one that does grows them by doubling from one. */
    private val slots = AtomicReference(NO_SLOTS)

    /** Loop only: the count of the head chunk's first byte. */
    private var headStart = 0L

    /** The sender's waits so far: moved only by the sender. */
    private var waits = 0

    fun nextWait(): Int = ++waits

    /** The chunk goes back to the pool it was lent from. */
    protected abstract fun free(chunk: ReadBuffer)

    /** The address of the chunk's memory, at index zero. */
    protected abstract fun addressOf(chunk: ReadBuffer): Long

    // ---- the gate ----

    fun enter(side: Long): GateEntry {
        while (true) {
            val now = gate.load()
            if ((now and CLOSED) != 0L) return GateEntry.Closed
            if (gate.compareAndSet(now, now or side)) return GateEntry.In
        }
    }

    fun leave(side: Long): GateExit {
        while (true) {
            val now = gate.load()
            val left = now and side.inv()
            val owes = (left and CLOSED) != 0L && (left and INSIDE) == 0L
            if (gate.compareAndSet(now, if (owes) left or FREED else left)) return if (owes) GateExit.FreeNow else GateExit.Stay
        }
    }

    fun close(): GateExit {
        while (true) {
            val now = gate.load()
            if ((now and CLOSED) != 0L) return GateExit.Stay
            val owes = (now and INSIDE) == 0L
            if (gate.compareAndSet(now, if (owes) now or CLOSED or FREED else now or CLOSED)) {
                return if (owes) GateExit.FreeNow else GateExit.Stay
            }
        }
    }

    // ---- the feed ----

    /** Moves the stream's feed from idle to scheduled: [StateMove.Moved] when this call did, so it hands the feed to the loop. */
    fun scheduleFeed(): StateMove {
        while (true) {
            val now = gate.load()
            if ((now and FEED) != 0L) return StateMove.Stayed
            if (gate.compareAndSet(now, now or FEED)) return StateMove.Moved
        }
    }

    /** The loop picked the feed up: a later send schedules it again. */
    fun feedIdle() {
        while (true) {
            val now = gate.load()
            if (gate.compareAndSet(now, now and FEED.inv())) return
        }
    }

    /** Whether the feed is scheduled now, read for a failure's report only. */
    fun feedNow(): String = if ((gate.load() and FEED) != 0L) "scheduled" else "idle"

    // ---- the sender ----

    /** The bytes queued and not yet taken by quiche. */
    fun queued(): Int = (tail - head).toInt()

    /** The chunks queued so far, freed or not. */
    fun slotsQueued(): Long = slotTail

    /** The chunks the queue has room for. */
    fun slotsFree(): Int = SEND_SLOTS - (slotTail - slotHead).toInt()

    /** The count the next queued byte gets. */
    fun tailCount(): Long = tail

    /** The bytes copies may still add to the queue's own chunk: zero when the last chunk is not one. */
    fun openRoom(): Int = if (open == NONE_OPEN) 0 else openChunk().let { it.limit() - it.position() }

    /** The queue's own copy chunk that copies may still join; set by [publishCopy], read by the sender while [open] says one is. */
    private var copying: Array<PlatformBuffer> = NO_COPY

    /** The queue's own chunk copies join, its position the write offset; [openRoom] said it has room. An adopted run is never it. */
    fun openChunk(): PlatformBuffer = copying[0]

    private fun chunkAt(slot: Long): ReadBuffer = slots.load().let { it[(slot % it.size).toInt()] }

    /**
     * Queues [length] bytes of [chunk] as the last slot, sealing the open chunk before it; [kind] says whether copied
     * bytes may join it. The caller made sure a slot is free.
     */
    fun publishCopy(
        chunk: PlatformBuffer,
        length: Int,
    ) {
        sealOpen()
        // After the old open chunk is sealed, before the slot is published: a loop that sees the slot reads this chunk as the open one.
        if (copying.isEmpty()) copying = arrayOf(chunk) else copying[0] = chunk
        publish(chunk, length, ChunkKind.Copies)
    }

    /** [publishCopy] for a chunk nothing joins: memory adopted, or a copy that fills its chunk. */
    fun publishOwn(
        chunk: ReadBuffer,
        length: Int,
    ) {
        sealOpen()
        publish(chunk, length, ChunkKind.Own)
    }

    private fun sealOpen() {
        if (open != NONE_OPEN) seal(openChunk())
    }

    private fun publish(
        chunk: ReadBuffer,
        length: Int,
        kind: ChunkKind,
    ) {
        val slot = slotTail
        val into = room(slot, chunk)
        val at = (slot % into.size).toInt()
        into[at] = chunk
        // Set before the slot is published: a loop that sees the slot must not free a chunk copies still join.
        open =
            when (kind) {
                ChunkKind.Copies -> slot + 1
                ChunkKind.Own -> NONE_OPEN
            }
        slotTail = slot + 1
        tail = tail + length
    }

    /** Publishes [length] more bytes copied into the open chunk. */
    fun extend(length: Int) {
        tail = tail + length
    }

    /**
     * The array that holds [slot]: the one in use, or one twice its size with the queued chunks at their new places. Only
     * the sender grows it; a loop that read the old one reads the same chunks there.
     */
    private fun room(
        slot: Long,
        chunk: ReadBuffer,
    ): Array<ReadBuffer> {
        val now = slots.load()
        if (slot - slotHead < now.size) return now
        val grown = Array(maxOf(now.size * 2, 1)) { chunk }
        for (s in slotHead until slot) grown[(s % grown.size).toInt()] = now[(s % now.size).toInt()]
        slots.store(grown)
        return grown
    }

    // ---- the loop ----

    /** The bytes quiche took so far. */
    fun headCount(): Long = head

    /** The queue's counts now, read for a failure's report only. */
    internal fun counts(): String =
        "bytes queued $tail, taken $head, head chunk from $headStart; chunks " +
            "queued $slotTail, freed $slotHead, open+1 $open, gate ${gate.load()}"

    /**
     * Frees the chunks quiche took all of that nothing more can join, then answers the head chunk's bytes from the head.
     * Only the open chunk ends at the tail, which may not count a new slot yet; any other ends at its own length. Native
     * code reads the answer from the chunk's memory, so an answer that would pass the chunk's end raises
     * [SendPastChunkEnd] instead.
     */
    fun waiting(): Int {
        // The tail before the slots, and the slots before the array: a tail that counts a chunk's bytes comes with its slot.
        val queued = tail
        val tail = slotTail
        val sent = head
        var first = slotHead
        while (first < tail) {
            val chunk = chunkAt(first)
            val open = open == first + 1
            val end = if (open) queued else headStart + lengthOf(chunk)
            if (sent < end) {
                // The open chunk's bytes run from zero within its capacity; a sealed one's are its [position, limit).
                val from = (if (open) 0 else chunk.position()) + (sent - headStart)
                // Read from this chunk, never from [openChunk]: the sender may be copying into the next one already.
                val bound = if (open && chunk is PlatformBuffer) chunk.capacity else chunk.limit()
                if (from + (end - sent) > bound) sendPastChunkEnd(SendPastChunkEnd(first, from, end - sent, bound, queued, sent, headStart))
                return (end - sent).toInt()
            }
            if (open) return 0
            free(drop(first))
            headStart = end
            first++
            slotHead = first
        }
        return 0
    }

    /** The address of the head byte; [waiting] answered more than zero. */
    fun headAddress(): Long {
        val first = slotHead
        val chunk = chunkAt(first)
        val start = if (open == first + 1) 0 else chunk.position()
        return addressOf(chunk) + start + (head - headStart)
    }

    /** quiche took [length] bytes from the head. */
    fun took(length: Int) {
        head = head + length
    }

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
        var first = slotHead
        val tail = slotTail
        while (first < tail) free(drop(first++))
        slotHead = first
        open = NONE_OPEN
    }

    /** A sealed chunk's byte count. */
    private fun lengthOf(chunk: ReadBuffer): Int = chunk.limit() - chunk.position()

    /** The open chunk takes no more copies: its bytes become its [position, limit), from zero. */
    private fun seal(chunk: ReadBuffer) {
        chunk.setLimit(chunk.position())
        chunk.position(0)
    }

    /** Takes the chunk at queued [slot] off the queue; its place is not read again until a chunk is queued there. */
    private fun drop(slot: Long): ReadBuffer = chunkAt(slot)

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
    }
}

/** The slots of a queue that never queued a chunk: none, shared, never written. */
private val NO_SLOTS: Array<ReadBuffer> = arrayOf()

private val NO_COPY: Array<PlatformBuffer> = arrayOf()
