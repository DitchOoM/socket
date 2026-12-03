@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [SendChunks.enter] found: the side is inside, or the queue is closed and the side must not touch it. */
internal enum class GateEntry { In, Closed }

/** What a side leaving, or the close, owes: nothing, or freeing the queue's chunks, which falls to exactly one of them. */
internal enum class GateExit { Stay, FreeNow }

/** Whether bytes may still join a chunk: the queue's own chunk, a buffer handed over whole, or one value's own chunk. */
internal enum class ChunkKind { Copies, HandedOver, Own }

/** What a place in the queue's array holds: no chunk, or the seat of the chunk queued there. */
internal sealed interface ChunkSlot {
    /** A place no chunk is queued in. */
    data object Vacant : ChunkSlot

    /**
     * A place's own holder of the chunk queued there: made the first time the sender queues at that place and seated
     * again each time the place comes round, so queuing a chunk allocates nothing. Set by the sender before it publishes
     * the place, read by the loop after. Off the queue it still names its last chunk, already back in the pool: only a
     * queued place is read.
     */
    @Queue
    class Seat(
        first: PlatformBuffer,
    ) : ChunkSlot {
        private val held = AtomicReference(first)

        /** The chunk queued at this seat's place. */
        fun chunk(): PlatformBuffer = held.load()

        /** Seats [chunk] at this place, before the sender publishes it. */
        fun seat(chunk: PlatformBuffer) = held.store(chunk)
    }
}

/**
 * A stream's send queue as chunks of memory in order: buffers handed over whole, and the queue's own chunk that copied
 * bytes join while it is the last. One sender and the loop: the sender owns the tail, the loop the head, and each
 * [enter]s before it touches a chunk. The chunks go back once, by whichever of the [close] and the last side to leave
 * after it comes last; before that, the loop frees each chunk once quiche took all of it and nothing more can join it.
 * Lock-free: every shared word is one slot of an atomic array, changed by store or compare-and-set.
 *
 * Counts are of bytes since the stream began. A chunk's bytes are its own [position, limit) once sealed or handed
 * over; the open chunk's run from zero to the tail, its position being the sender's write offset. A place
 * no chunk is queued in holds [ChunkSlot.Vacant]; the sender keeps each place's [ChunkSlot.Seat] to seat the next chunk.
 *
 * A value the sender encodes ([encodeIn]) is written in place, past the tail, and counted only when its encoder
 * returned: the loop reads up to the tail, so it never reads a byte of a value still being encoded or rolled back.
 */
@Queue
internal abstract class SendChunks(
    firstSlots: Int = SEND_FIRST_SLOTS,
    private val ownChunkPast: Int = OUTBOX_CAPACITY,
) {
    private val words = AtomicLongArray(WORDS)

    /** Sender only: the writer every value is encoded through, made for the first value, so a stream that sends none pays nothing. */
    private var writer: ValueWriter = ValueWriter.Unmade
    private val slots = AtomicReference(vacant(firstSlots))

    /** Sender only: each place's seat once one was made there, at the same index as in [slots]. */
    private var seats = vacant(firstSlots)

    /** Loop only: the count of the head chunk's first byte. */
    private var headStart = 0L

    /** The chunk goes back to the pool it was lent from. */
    protected abstract fun free(chunk: PlatformBuffer)

    /** The address of the chunk's memory, at index zero. */
    protected abstract fun addressOf(chunk: PlatformBuffer): Long

    /** Sender: pool memory of at least [size] bytes, with an address, ready to be written from zero, for a value's chunk. */
    protected abstract fun fresh(size: Int): PlatformBuffer

    /** Sender: our FIN is asked for after the byte counted [at], before the bytes that end there are published. */
    protected abstract fun asksFinAt(at: Long)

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

    private fun chunkAt(slot: Long): PlatformBuffer = seated(slot, slots.load().let { it[(slot % it.size).toInt()] }).chunk()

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
        val into = room(slot)
        val at = (slot % into.size).toInt()
        into[at] = seatFor(at, chunk)
        // Set before the slot is published: a loop that sees the slot must not free a chunk copies still join.
        words.storeAt(
            OPEN,
            when (kind) {
                ChunkKind.Copies -> slot + 1
                ChunkKind.HandedOver, ChunkKind.Own -> NONE_OPEN
            },
        )
        words.storeAt(SLOT_TAIL, slot + 1)
        words.storeAt(TAIL, words.loadAt(TAIL) + length)
    }

    /** Publishes [length] more bytes copied into the open chunk. */
    fun extend(length: Int) = words.storeAt(TAIL, words.loadAt(TAIL) + length)

    /**
     * Inside the gate: encodes [value] in place, all or none. It joins the open chunk when [stated] lets it fit the room
     * there; a value that does not fit leaves the open chunk as it was and is encoded again into a fresh chunk of the
     * size it needs, its own when past [ownChunkPast]. [Queued.Part] when it needs a chunk and no slot is free;
     * [Placed.TooLarge] past [VALUE_MAX_BYTES]. What [encoder] throws leaves the queue as it was and is rethrown unchanged.
     */
    fun <T> encodeIn(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
        stated: WireSize,
    ): Placed {
        val context = EncodeContext.Empty
        var size =
            when (stated) {
                is WireSize.Exact -> stated.bytes
                is WireSize.BackPatch -> encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
            }
        val open = openRoom()
        if (open > 0 && (stated is WireSize.BackPatch || size <= open)) {
            val chunk = openChunk()
            val start = chunk.position()
            val writer = writerAt(chunk, start, open)
            freedIfThrown({ chunk.position(start) }) { encoder.encode(writer, value, context) }
            val needed = writer.needed()
            if (needed <= open) {
                chunk.position(start + needed)
                if (end == WriteEnd.Finish) asksFinAt(tailCount() + needed)
                extend(needed)
                return Queued.All
            }
            chunk.position(start)
            if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
            size = needed
        }
        if (slotsFree() == 0) return Queued.Part
        while (true) {
            val chunk = fresh(maxOf(size, 1))
            val room = minOf(chunk.limit(), VALUE_MAX_BYTES)
            val writer = writerAt(chunk, 0, room)
            freedIfThrown({ free(chunk) }) { encoder.encode(writer, value, context) }
            val needed = writer.needed()
            if (needed <= room) return publishValue(chunk, needed, end)
            free(chunk)
            if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
            size = needed
        }
    }

    /** The sender's writer, aimed at [room] bytes of [into] from [start]. */
    private fun writerAt(
        into: PlatformBuffer,
        start: Int,
        room: Int,
    ): PastEndWriter =
        when (val made = writer) {
            is PastEndWriter -> made.also { it.aim(into, start, room) }
            is ValueWriter.Unmade -> PastEndWriter(into, room).also { it.aim(into, start, room) }.also { writer = it }
        }

    /** Queues a value of [length] bytes encoded from the start of [chunk]: its own chunk when past [ownChunkPast]. */
    private fun publishValue(
        chunk: PlatformBuffer,
        length: Int,
        end: WriteEnd,
    ): Placed {
        if (end == WriteEnd.Finish) asksFinAt(tailCount() + length)
        if (length == 0) {
            free(chunk)
            return Queued.All
        }
        if (length > ownChunkPast) {
            chunk.setLimit(length)
            chunk.position(0)
            publish(chunk, length, ChunkKind.Own)
        } else {
            chunk.position(length)
            publish(chunk, length, ChunkKind.Copies)
        }
        return Queued.All
    }

    /**
     * The array that holds [slot]: the one in use, or one twice its size with the queued chunks at their new places. Only
     * the sender grows it; a loop that read the old one reads the same chunks there.
     */
    private fun room(slot: Long): Array<ChunkSlot> {
        val now = slots.load()
        if (slot - words.loadAt(SLOT_HEAD) < now.size) return now
        val grown = vacant(now.size * 2)
        val grownSeats = vacant(now.size * 2)
        for (s in words.loadAt(SLOT_HEAD) until slot) {
            grown[(s % grown.size).toInt()] = now[(s % now.size).toInt()]
            grownSeats[(s % grown.size).toInt()] = seats[(s % now.size).toInt()]
        }
        seats = grownSeats
        slots.store(grown)
        return grown
    }

    /** The seat at place [at] with [chunk] in it: the place's own, made the first time the sender queues there. */
    private fun seatFor(
        at: Int,
        chunk: PlatformBuffer,
    ): ChunkSlot.Seat =
        when (val made = seats[at]) {
            is ChunkSlot.Seat -> made.also { it.seat(chunk) }
            is ChunkSlot.Vacant -> ChunkSlot.Seat(chunk).also { seats[at] = it }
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

    /** Takes the chunk at queued [slot] off the queue, leaving its place [ChunkSlot.Vacant]. */
    private fun drop(slot: Long): PlatformBuffer {
        val array = slots.load()
        val at = (slot % array.size).toInt()
        return seated(slot, array[at]).chunk().also { array[at] = ChunkSlot.Vacant }
    }

    /** The seat a queued [slot] holds; a vacant one is the queue's own defect. */
    private fun seated(
        slot: Long,
        held: ChunkSlot,
    ): ChunkSlot.Seat =
        when (held) {
            is ChunkSlot.Seat -> held
            is ChunkSlot.Vacant -> sendSlotVacant(slot)
        }

    private fun vacant(size: Int): Array<ChunkSlot> = Array(size) { ChunkSlot.Vacant }

    companion object {
        const val SENDER = 1L
        const val LOOP = 2L
        private const val INSIDE = SENDER or LOOP
        private const val CLOSED = 4L

        /** The OPEN word holds the open chunk's slot plus one, so its initial zero is "none open". */
        private const val NONE_OPEN = 0L
        private const val FREED = 8L

        private const val TAIL = 0
        private const val HEAD = 1
        private const val SLOT_TAIL = 2
        private const val SLOT_HEAD = 3
        private const val OPEN = 4
        private const val GATE = 5
        private const val WORDS = 6
    }
}

/** The chunks one stream queues at most. */
internal const val SEND_SLOTS = 64

/** The slots a stream's queue starts with; it grows to [SEND_SLOTS] as it fills. */
internal const val SEND_FIRST_SLOTS = 4

/** A send queue's writer for values: not made until its first value, then that [PastEndWriter] for every value after. */
internal sealed interface ValueWriter {
    data object Unmade : ValueWriter
}
