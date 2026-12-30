@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.DatagramQueueBound
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.resume

/** What [SessionDatagramRing.offer] did with a datagram. */
internal enum class RingOffer {
    /** Copied into a slot for the reader; when the ring was full, the oldest queued datagram was dropped and counted. */
    Queued,

    /** Dropped and counted: the slot it needed is still being read, by a reader whose block outlasted a whole ring of arrivals. */
    DroppedNewest,

    /** The ring is closed: nothing was copied. */
    Closed,
}

/** Told of each datagram [SessionDatagramRing.offer] queues, before a reader can have it: a reader never holds one that is not counted. */
internal interface RingTally {
    fun queued()

    /** Queued in the place of the oldest, which is lost. */
    fun queuedForTheOldest()

    /** Nobody counts what is queued. */
    data object None : RingTally {
        override fun queued() = Unit

        override fun queuedForTheOldest() = Unit
    }
}

/** No one: whose the datagram in a slot is before there was one. */
private val NOBODY = SocketAddress(IpAddress.V4(0), Port(1))

/**
 * One slot of the ring. [sequence] says whose it is, for the position p it serves next: p, free for the producer; p + 1, a
 * datagram published for the reader. The producer writes [bytes] (made again only for a larger datagram), [length] and [from]
 * before publishing; the reader reads them after it took the position.
 */
internal class RingSlot(
    position: Long,
    var bytes: PlatformBuffer,
) {
    val sequence = AtomicLong(position)
    var length: Int = 0
    var from: SocketAddress = NOBODY
}

/** The ring's slots, or [Unmade] before the first datagram. */
internal sealed interface RingParts {
    data object Unmade : RingParts

    class Made(
        val slots: Array<RingSlot>,
    ) : RingParts
}

/** A reader parked on an empty ring, or none. */
private sealed interface Waiter {
    data object None : Waiter

    class Parked(
        val reader: CancellableContinuation<Unit>,
    ) : Waiter
}

/**
 * A queued session's received datagrams, copied by its connection's one demux (the only producer) into [bound] slots made
 * at the first datagram (a slot's memory is made again only for a larger datagram), and lent from there to one reader at a
 * time: a datagram costs a copy and no allocation. Full, the oldest queued datagram is overwritten and counted in
 * [dropped]. A slot whose reader is still in its block is never overwritten: a datagram that needs it is dropped and
 * counted instead. Lock-free: positions are claimed by compare-and-set on [head], each slot published by its sequence.
 * [close] refuses every later offer and take; the memory goes once no offer or take is inside.
 */
internal class SessionDatagramRing(
    bound: DatagramQueueBound,
    private val factory: BufferFactory,
    private val tally: RingTally = RingTally.None,
) {
    internal val capacity: Int = bound.datagrams
    private val parts = AtomicReference<RingParts>(RingParts.Unmade)
    private val head = AtomicLong(0)

    /** The next position the producer fills: the producer's alone. */
    private var tail = 0L
    private val drops = AtomicLong(0)
    private val waiter = AtomicReference<Waiter>(Waiter.None)

    /** Offers and takes inside, and the closed mark: whoever leaves a closed ring last, or closes an idle one, frees it. */
    private val inside = AtomicInt(0)
    private val freed = AtomicInt(KEPT)

    /** Datagrams dropped for want of a slot while the ring was open. */
    val dropped: Long get() = drops.load()

    /** Whether the slots' memory has been given back: only after the close, with nobody inside. */
    val isFreed: Boolean get() = freed.load() == FREED

    /** The producer: copies the remaining bytes of [lent], a datagram of [from]'s, into the next slot, which moves [lent] past them. */
    fun offer(
        lent: ReadBuffer,
        from: SocketAddress,
    ): RingOffer {
        if (!enter()) return RingOffer.Closed
        try {
            val slots = made(lent.remaining())
            val at = tail
            val slot = slots[slotIndex(at)]
            // The producer alone counts drops.
            val before = dropped
            if (!claim(slot, at)) {
                drops.addAndFetch(1L).let { }
                return RingOffer.DroppedNewest
            }
            val length = lent.remaining()
            val bytes = room(slot, length)
            bytes.position(0)
            bytes.setLimit(bytes.capacity)
            bytes.write(lent)
            slot.length = length
            slot.from = from
            if (dropped == before) tally.queued() else tally.queuedForTheOldest()
            slot.sequence.store(at + 1)
            tail = at + 1
        } finally {
            leave()
        }
        wake()
        return RingOffer.Queued
    }

    /**
     * Takes the slot at [at] for the producer: free, or holding the oldest queued datagram, which is dropped and counted.
     * Answers false only when a reader took that datagram and is still reading it.
     */
    private fun claim(
        slot: RingSlot,
        at: Long,
    ): Boolean {
        if (slot.sequence.load() == at) return true
        val oldest = at - capacity
        if (head.compareAndSet(oldest, oldest + 1)) {
            drops.addAndFetch(1L).let { }
            return true
        }
        // A reader claimed the oldest first: the slot is the producer's once that reader gave it back.
        return slot.sequence.load() == at
    }

    /** [slot]'s memory, made larger for [length] bytes when it is smaller; the old memory goes once the new is made. */
    private fun room(
        slot: RingSlot,
        length: Int,
    ): PlatformBuffer {
        if (slot.bytes.capacity >= length) return slot.bytes
        val bytes = factory.allocate((roomFor(length)).bytes)
        slot.bytes.freeIfNeeded()
        slot.bytes = bytes
        return bytes
    }

    /**
     * The reader: lends the oldest datagram, and says whose it is, to [block] and answers what it made, or [empty]'s answer when none is queued,
     * or [closed]'s once the ring is closed. The slot is the reader's until [block] returns.
     */
    inline fun <R> take(
        block: (ReadBuffer, SocketAddress) -> R,
        empty: () -> R,
        closed: () -> R,
    ): R {
        if (!enter()) return closed()
        try {
            val slots =
                when (val now = partsNow()) {
                    is RingParts.Unmade -> return empty()
                    is RingParts.Made -> now.slots
                }
            while (true) {
                val at = headNow()
                val slot = slots[slotIndex(at)]
                val sequence = slot.sequence.load()
                if (sequence < at + 1) return empty()
                if (sequence == at + 1 && claimHead(at)) {
                    try {
                        return block(lend(slot), slot.from)
                    } finally {
                        // The slot is the producer's again, for the position a whole ring later.
                        slot.sequence.store(at + capacity)
                    }
                }
            }
        } finally {
            leave()
        }
    }

    /** The reader: suspends until a datagram is queued or the ring is closed. One reader at a time. */
    suspend fun awaitArrival() {
        if (ready()) return
        suspendCancellableCoroutine { reader ->
            val parked = Waiter.Parked(reader)
            waiter.store(parked)
            // Parked before looking again, and the producer publishes before it looks for a parked reader: one sees the other.
            if (ready() && waiter.compareAndSet(parked, Waiter.None)) reader.resume(Unit)
            reader.invokeOnCancellation { waiter.compareAndSet(parked, Waiter.None).let { } }
        }
    }

    /** Refuses every later offer and take and wakes a parked reader; the memory goes when the last one inside leaves. */
    fun close() {
        while (true) {
            val seen = inside.load()
            if (seen and CLOSED != 0) return
            if (inside.compareAndSet(seen, seen or CLOSED)) {
                if (seen == 0) free()
                break
            }
        }
        wake()
    }

    private fun ready(): Boolean {
        if (inside.load() and CLOSED != 0) return true
        val slots =
            when (val now = parts.load()) {
                is RingParts.Unmade -> return false
                is RingParts.Made -> now.slots
            }
        val at = head.load()
        return slots[slotIndex(at)].sequence.load() == at + 1
    }

    private fun wake() {
        val now = waiter.load()
        if (now is Waiter.Parked && waiter.compareAndSet(now, Waiter.None)) now.reader.resume(Unit)
    }

    internal fun enter(): Boolean {
        if (inside.incrementAndFetch() and CLOSED == 0) return true
        leave()
        return false
    }

    internal fun leave() {
        if (inside.decrementAndFetch() == CLOSED) free()
    }

    internal fun partsNow(): RingParts = parts.load()

    internal fun slotIndex(at: Long): Int = (at % capacity).toInt()

    /** [slot]'s datagram, from its start to its length. */
    internal fun lend(slot: RingSlot): ReadBuffer {
        val bytes = slot.bytes
        bytes.position(0)
        bytes.setLimit(slot.length)
        return bytes
    }

    internal fun headNow(): Long = head.load()

    internal fun claimHead(at: Long): Boolean = head.compareAndSet(at, at + 1)

    private fun free() {
        if (!freed.compareAndSet(KEPT, FREED)) return
        when (val now = parts.load()) {
            is RingParts.Unmade -> Unit
            is RingParts.Made -> for (slot in now.slots) slot.bytes.freeIfNeeded()
        }
    }

    /** The slots, made at the first datagram, [first] bytes long, each with room for one of its size. */
    private fun made(first: Int): Array<RingSlot> {
        when (val now = parts.load()) {
            is RingParts.Made -> return now.slots
            is RingParts.Unmade -> Unit
        }
        // The producer alone makes the parts, so no other store can race this one.
        val room = roomFor(first)
        val slots = Array(capacity) { RingSlot(it.toLong(), factory.allocate(room.bytes)) }
        parts.store(RingParts.Made(slots))
        return slots
    }

    private companion object {
        const val CLOSED = 1 shl 30
        const val KEPT = 0
        const val FREED = 1
        const val SMALLEST_SLOT = 64

        /** A power of two at least [length]: a slot grows a few times at most, however its datagrams' sizes wander. */
        fun roomFor(length: Int): Int {
            var room = SMALLEST_SLOT
            while (room < length) room = room shl 1
            return room
        }
    }
}
