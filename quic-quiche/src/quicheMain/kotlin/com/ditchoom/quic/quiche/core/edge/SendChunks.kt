@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.udp.ChainLinks
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [SendChunks.enter] found: the side is inside, or the queue is closed and the side must not touch it. */
internal enum class GateEntry { In, Closed }

/** What a side leaving, or the close, owes: nothing, or freeing the queue's chunks, which falls to exactly one of them. */
internal enum class GateExit { Stay, FreeNow }

/**
 * One queued chunk: its memory and everything the loop needs to read its bytes, so the loop never asks the queue
 * which chunk it is looking at. A [CopyChunk] is the queue's own memory that copied bytes join while it is the last
 * chunk; an [OwnChunk] is memory sealed whole, adopted or filled by one value.
 */
internal abstract class SendChunk {
    abstract val memory: ReadBuffer

    /** The index in [memory] of the chunk's first byte. */
    abstract val start: Int

    /** Where the memory native code may read ends. */
    abstract val bound: Int

    /** The bytes the chunk holds now, from [start]. */
    abstract fun length(): Int

    /** Whether more bytes may still join the chunk, given whether it is the last one queued. */
    abstract fun joinable(last: Boolean): Boolean
}

/** The queue's last chunk while copied bytes may join it, or none: what the sender asks of it, so the sender never meets a chunk it cannot join. */
internal interface OpenChunk {
    /** The bytes copies may still add. */
    fun room(): Int

    /** Copies [length] bytes of [from] at [at] after what the chunk holds, and publishes them; [length] is at most [room]. */
    fun join(
        from: ReadBuffer,
        at: Int,
        length: Int,
    )

    /** Publishes [length] bytes already written into the chunk's room. */
    fun grew(length: Int)

    /** Starts [chain] in the chunk's room, or in a fresh chunk when it has none. */
    fun begin(
        chain: ChainLinks,
        hint: Int,
    )

    /** The last chunk is not one copies join: an own chunk, or none yet. */
    data object None : OpenChunk {
        override fun room(): Int = 0

        override fun join(
            from: ReadBuffer,
            at: Int,
            length: Int,
        ) = Unit

        override fun grew(length: Int) = Unit

        override fun begin(
            chain: ChainLinks,
            hint: Int,
        ) = chain.beginFresh(hint)
    }
}

/** A chunk of the queue's own memory, from index zero: [written] is what the sender published of it; it is sealed once another chunk follows. */
@Queue
internal class CopyChunk(
    override val memory: PlatformBuffer,
    capacity: Int,
    written: Int,
) : SendChunk(),
    OpenChunk {
    @Volatile var written = written
        private set

    override val start: Int get() = 0
    override val bound: Int = capacity

    override fun length(): Int = written

    override fun joinable(last: Boolean): Boolean = last

    override fun room(): Int = bound - written

    override fun join(
        from: ReadBuffer,
        at: Int,
        length: Int,
    ) {
        copyInto(from, at, memory, length)
        grew(length)
    }

    override fun grew(length: Int) {
        written += length
    }

    override fun begin(
        chain: ChainLinks,
        hint: Int,
    ) {
        if (room() == 0) chain.beginFresh(hint) else chain.beginIn(memory, memory.position(), room(), hint)
    }
}

/** Memory whose bytes are fixed when it is queued: a run from [start] of [length] bytes, native reads ending at [bound]. */
internal class OwnChunk(
    override val memory: ReadBuffer,
    override val start: Int,
    private val length: Int,
    override val bound: Int,
) : SendChunk() {
    override fun length(): Int = length

    override fun joinable(last: Boolean): Boolean = false
}

/**
 * A stream's send queue as chunks of memory in order: chunks sealed whole, and the queue's own chunk that copied
 * bytes join while it is the last. One sender and the loop: the sender owns the tail, the loop the head, and each
 * [enter]s before it touches a chunk. The chunks go back once, by whichever of the [close] and the last side to leave
 * after it comes last; before that, the loop frees each chunk once quiche took all of it and nothing more can join it.
 * A sender may stay inside for as long as its encoder runs, so what the queue still held is said ([over]) before that: by the [close]
 * that finds only the sender inside, which is a side of its own ([CLOSER]) while it says it, or by the loop as it leaves.
 * Lock-free: the gate changes by compare-and-set, every other shared word has one writer.
 *
 * Counts are of bytes since the stream began. Each chunk carries its own memory, start, length and bound ([SendChunk]),
 * and the open chunk is the last one queued, so the loop reads a chunk only from the chunk it looks at. Only a queued
 * place is read: one off the queue still names a chunk already back in the pool, or the one that grew the array.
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

    /** The slots, from none: a stream that never sends takes none, and one that does grows them by doubling from one. */
    private val slots = AtomicReference(NO_SLOTS)

    /**
     * The loop's: the count of the head chunk's first byte. Once the queue is closed the loop needs it no more, and it is the count up to
     * which [over] was told, written by whoever tells, inside.
     */
    private var headStart = 0L

    /** The sender's waits so far: moved only by the sender. */
    private var waits = 0

    fun nextWait(): Int = ++waits

    /** The chunk goes back to the pool it was lent from. */
    protected abstract fun free(chunk: ReadBuffer)

    /**
     * The queue is over with [left] more bytes after the first [taken] never handed out. Told of every byte once, before any chunk goes back
     * and while a sender may still be inside.
     */
    protected abstract fun over(
        taken: Long,
        left: Long,
    )

    /** The sender queued [left] bytes and found, leaving, that the queue closed meanwhile: its call is refused, so nobody was told they are taken. */
    protected abstract fun refused(left: Long)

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
            // The sender alone stays in a closed queue, for as long as its encoder likes: what the queue held is said now.
            if (side != SENDER && (left and CLOSED) != 0L && (left and INSIDE) == SENDER) tell()
            val owes = (left and CLOSED) != 0L && (left and INSIDE) == 0L
            if (gate.compareAndSet(now, if (owes) left or FREED else left)) return if (owes) GateExit.FreeNow else GateExit.Stay
        }
    }

    fun close(): GateExit {
        while (true) {
            val now = gate.load()
            if ((now and CLOSED) != 0L) return GateExit.Stay
            when (now and INSIDE) {
                0L -> if (gate.compareAndSet(now, now or CLOSED or FREED)) return GateExit.FreeNow
                SENDER -> if (gate.compareAndSet(now, now or CLOSED or CLOSER)) return leave(CLOSER)
                // The loop is inside, and says it as it leaves.
                else -> if (gate.compareAndSet(now, now or CLOSED)) return GateExit.Stay
            }
        }
    }

    /** Inside, in a closed queue the loop is done with: says what the queue holds and was not said yet. */
    private fun tell() {
        val from = maxOf(head, headStart)
        val upTo = tail
        if (upTo > from) over(head, upTo - from)
        headStart = maxOf(from, upTo)
    }

    /** Whether the queue is closed with bytes the loop never took: what a sender just queued went nowhere. */
    fun lostBytes(): Boolean = (gate.load() and CLOSED) != 0L && head < tail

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

    /** Sender only: the last chunk queued while copies may join it, else none. */
    private var copying: OpenChunk = OpenChunk.None

    /** The last chunk queued, as the sender sees it. */
    fun open(): OpenChunk = copying

    /** The bytes copies may still add to the queue's own chunk: zero when the last chunk is not one. */
    fun openRoom(): Int = copying.room()

    /** Copies [length] bytes of [from] at [at] into the open chunk, after what it holds, and publishes them. */
    fun joinOpen(
        from: ReadBuffer,
        at: Int,
        length: Int,
    ) {
        copying.join(from, at, length)
        tail = tail + length
    }

    private fun chunkAt(slot: Long): SendChunk = slots.load().let { it[(slot % it.size).toInt()] }

    /** Queues [length] bytes of [chunk], from its start, as the last slot; copied bytes may join it. The caller made sure a slot is free. */
    fun publishCopy(
        chunk: PlatformBuffer,
        length: Int,
    ) {
        val queued = CopyChunk(chunk, chunk.capacity, length)
        // Open for copies only once it is in the queue: a publish that throws (no memory for a larger queue) leaves the chunk the
        // caller's to free, and nothing may join it then.
        publish(queued)
        copying = queued
    }

    /** [publishCopy] for a chunk nothing joins: memory adopted, or a copy that fills its chunk; its bytes are [position, position + length). */
    fun publishOwn(
        chunk: ReadBuffer,
        length: Int,
    ) {
        copying = OpenChunk.None
        publish(OwnChunk(chunk, chunk.position(), length, chunk.limit()))
    }

    private fun publish(chunk: SendChunk) {
        val slot = slotTail
        val into = room(slot, chunk)
        into[(slot % into.size).toInt()] = chunk
        slotTail = slot + 1
        tail = tail + chunk.length()
    }

    /** Publishes [length] more bytes copied into the open chunk. */
    fun extend(length: Int) {
        copying.grew(length)
        tail = tail + length
    }

    /**
     * The array that holds [slot]: the one in use, or one twice its size with the queued chunks at their new places. Only
     * the sender grows it; a loop that read the old one reads the same chunks there.
     */
    private fun room(
        slot: Long,
        chunk: SendChunk,
    ): Array<SendChunk> {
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
            "queued $slotTail, freed $slotHead, gate ${gate.load()}"

    /**
     * Frees the chunks quiche took all of that nothing more can join, then answers the head chunk's bytes from the head.
     * The slots are read before any chunk's length: a chunk that is not the last is sealed, so its length is final.
     * Native code reads the answer from the chunk's memory, so an answer that would pass the chunk's bound raises
     * [SendPastChunkEnd] instead.
     */
    fun waiting(): Int {
        val tail = slotTail
        val sent = head
        var first = slotHead
        while (first < tail) {
            val chunk = chunkAt(first)
            val end = headStart + chunk.length()
            if (sent < end) {
                val from = chunk.start + (sent - headStart)
                if (from + (end - sent) > chunk.bound) {
                    sendPastChunkEnd(SendPastChunkEnd(first, from, end - sent, chunk.bound, this.tail, sent, headStart))
                }
                return (end - sent).toInt()
            }
            if (chunk.joinable(last = first + 1 == tail)) return 0
            free(chunk.memory)
            headStart = end
            first++
            slotHead = first
        }
        return 0
    }

    /** The address of the head byte; [waiting] answered more than zero. */
    fun headAddress(): Long {
        val chunk = chunkAt(slotHead)
        return addressOf(chunk.memory) + chunk.start + (head - headStart)
    }

    /** quiche took [length] bytes from the head. */
    fun took(length: Int) {
        head = head + length
    }

    /** [side] leaves; the last to leave after the close returns the queue's chunks to the pool. */
    fun leaveFreeing(side: Long) =
        when (leave(side)) {
            GateExit.FreeNow -> {
                // Whoever closed the queue, or the loop, said what it held before this sender's call: the rest is the call's own.
                if (side == SENDER) refused(tail - maxOf(head, headStart)).also { headStart = tail }
                freeAll()
            }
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
        tell()
        var first = slotHead
        val tail = slotTail
        while (first < tail) free(chunkAt(first++).memory)
        slotHead = first
    }

    companion object {
        const val SENDER = 1L
        const val LOOP = 2L

        /** The close that found the sender alone inside, while it says what the queue held. */
        private const val CLOSER = 32L
        private const val INSIDE = SENDER or LOOP or CLOSER
        private const val CLOSED = 4L

        private const val FREED = 8L

        /** The gate word's bit for the stream's feed: handed to the loop and not yet picked up. */
        private const val FEED = 16L
    }
}

/** The slots of a queue that never queued a chunk: none, shared, never written. */
private val NO_SLOTS: Array<SendChunk> = arrayOf()
