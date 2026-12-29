@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.time.LoopClock
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * A connection's RFC 9221 send queue: any thread offers, and the connection takes from the head. At most [bound]
 * datagrams are held, counted from admission until the connection says they [left] the send path: one taken and at the
 * door, or in quiche's queue, still holds its place. Past the bound a new datagram is refused, or under
 * [Overflow.EvictOldest] the oldest queued one is dropped, counted, and its place goes to the new one. Each
 * datagram is copied or encoded into a slot borrowed, with its memory made, before it is admitted, so nothing is
 * allocated or evicted for a datagram that cannot be held or is too large; the slots and the ring are made at the
 * first offer, so a connection that never sends holds neither. Closed by the connection at its close point; its memory
 * goes once no offer is inside.
 */
@Queue
internal class DatagramQueue(
    private val bound: Int,
    private val overflow: Overflow,
    private val factory: BufferFactory,
    private val clock: LoopClock,
    private val counts: ConnCounts,
    /** Slots beyond the bound, for senders that hold one while their datagram is being admitted. */
    private val slotSlack: Int = SLOT_SLACK,
) {
    private val parts = AtomicReference<QueueParts>(QueueParts.Unmade)
    private val life = AtomicReference<QueueLife>(QueueLife.Open)
    private val held = AtomicInt(0)

    /** Offers inside, and the closed mark: whoever leaves a closed queue last, or closes an empty one, drops it. */
    private val inside = AtomicInt(0)
    private val freed = AtomicInt(KEPT)
    private val feed = AtomicInt(IDLE)

    /** The work that feeds this queue's datagrams to quiche; in at most one inbox at a time, by [wantsFeed]. */
    val feedWork = FeedWork(this)

    /** Datagrams held at or below which senders waiting for room are woken. */
    val lowWater: Int = bound / LOW_WATER_DIVISOR

    /** Any thread: datagrams admitted that have not [left]; stale by the time it returns. */
    fun size(): Int = held.load()

    fun life(): QueueLife = life.load()

    /** The ring and slots, or [QueueParts.Unmade] before the first offer. */
    fun parts(): QueueParts = parts.load()

    /**
     * Any thread: queues the [length] remaining bytes of [payload] as one datagram, copied once into a slot; [queuing]
     * hears its length once the offer has left the queue.
     */
    fun offer(
        payload: ReadBuffer,
        length: Int,
        queuing: Queuing = Queuing.Unheard,
    ): Offered =
        entered { made -> placed(made, length) { memory -> copied(memory, payload, length) } }
            .also { if (it === Offered.Queued) queuing.queued(this, length) }

    /**
     * Any thread: encodes [value] with [encoder] straight into a slot, as one datagram of at most [room] bytes; [queuing]
     * hears the length it was encoded to once the offer has left the queue. A value that needs more is
     * [Offered.TooLarge], found by the encode, and its slot goes back; nothing is evicted for it. What [encoder] throws is
     * rethrown unchanged, with the slot back.
     */
    fun <T> offer(
        value: T,
        encoder: Encoder<T>,
        room: Int,
        queuing: Queuing = Queuing.Unheard,
    ): Offered {
        var length = 0
        val offered = entered { made -> placed(made, room) { memory -> encoded(memory, value, encoder, room).also { length = it } } }
        if (offered === Offered.Queued) queuing.queued(this, length)
        return offered
    }

    /** [open] with the queue's parts while the queue is open, counted inside, so its memory stays until the offer leaves. */
    private inline fun entered(open: (QueueParts.Made) -> Offered): Offered {
        inside.incrementAndFetch().let { }
        try {
            return when (val now = life.load()) {
                is QueueLife.Closed -> now
                is QueueLife.Open -> open(made())
            }
        } finally {
            leave()
        }
    }

    /**
     * Borrows a slot with memory for [room] bytes, has [fill] put the datagram there and answer its length, or what it
     * needs past [room], then admits and publishes it. The slot goes back on every way out but a publish.
     */
    private inline fun placed(
        made: QueueParts.Made,
        room: Int,
        fill: (SlotMemory.Made) -> Int,
    ): Offered {
        if (overflow == Overflow.RefuseNew && held.load() >= bound) return Offered.Full
        val slot =
            when (val taken = made.slots.take()) {
                is DatagramSlot -> taken
                is SlotTake.None -> return Offered.Contended
            }
        var admission = Admission.Out
        var placed = Put.Blocked
        try {
            val memory =
                when (val readied = slot.ready(factory, room)) {
                    is SlotMemory.Made -> readied
                    is Readied.Failed -> return Offered.NoMemory(readied.failure)
                }
            val length = fill(memory)
            if (length > room) return Offered.TooLarge(length)
            admission = admit(made)
            when (admission) {
                Admission.In -> Unit
                Admission.Out -> return Offered.Full
                Admission.Contended -> return Offered.Contended
            }
            slot.carries(length, clock.now())
            placed = made.ring.put(slot)
            return when (placed) {
                Put.Placed -> Offered.Queued
                Put.Blocked -> Offered.Contended
            }
        } finally {
            when (placed) {
                Put.Placed -> Unit
                Put.Blocked -> {
                    made.slots.give(slot)
                    if (admission == Admission.In) held.decrementAndFetch().let { }
                }
            }
        }
    }

    /**
     * A place among the [bound]: a free one, or under eviction the oldest queued datagram's, which is dropped. An evicting
     * offer that finds none queued while the bound is taken by offers being admitted tries [PATIENCE] times.
     */
    private fun admit(made: QueueParts.Made): Admission {
        var tries = 0
        while (true) {
            val seen = held.load()
            if (seen < bound) {
                if (held.compareAndSet(seen, seen + 1)) return Admission.In
                continue
            }
            when (overflow) {
                Overflow.RefuseNew -> return Admission.Out
                Overflow.EvictOldest ->
                    when (val oldest = made.ring.take()) {
                        is DatagramSlot -> {
                            made.slots.give(oldest)
                            counts.datagramEvicted()
                            return Admission.In
                        }
                        is Head.Empty -> if (++tries >= PATIENCE) return Admission.Contended
                    }
            }
        }
    }

    /** The connection: the oldest queued datagram, which is its own until [done]; it holds its place until it [left]. */
    fun take(): Head =
        when (val now = parts.load()) {
            is QueueParts.Unmade -> Head.Empty
            is QueueParts.Made -> now.ring.take()
        }

    /** The connection: [count] datagrams it took left the send path, sent or dropped; their places are free again. */
    fun left(count: Int) {
        held.addAndFetch(-count).let { }
    }

    /** The connection is done with [slot]'s memory: quiche copied its datagram, or it was dropped; its slot is free again. */
    fun done(slot: DatagramSlot) =
        when (val now = parts.load()) {
            is QueueParts.Unmade -> Unit
            is QueueParts.Made -> now.slots.give(slot)
        }

    /**
     * The connection: frees the memory of free slots beyond [keep]; nothing once it closed the queue, whose memory the
     * last offer out may be freeing.
     */
    fun trim(keep: Int) {
        if (life.load() is QueueLife.Closed) return
        when (val now = parts.load()) {
            is QueueParts.Unmade -> Unit
            is QueueParts.Made -> now.slots.trim(keep)
        }
    }

    /** Any thread: the time of this queue's clock. */
    fun now(): Nanos = clock.now()

    /**
     * The connection: [use] with the address of [room] bytes of a free slot, which it may not write past; nothing where no slot is free or no memory
     * is to be had.
     */
    inline fun lend(
        room: Int,
        use: (Long) -> Unit,
    ) {
        val slots = made().slots
        when (val slot = slots.take()) {
            is SlotTake.None -> Unit
            is DatagramSlot -> {
                when (val memory = slot.ready(factory, room)) {
                    is SlotMemory.Made -> use(memory.bytes.address)
                    is Readied.Failed -> Unit
                }
                slots.give(slot)
            }
        }
    }

    /** Any thread, after an offer: [Feed.Hand] when the connection must be handed [feedWork], once until it runs. */
    fun wantsFeed(): Feed = if (feed.compareAndSet(IDLE, QUEUED)) Feed.Hand else Feed.Handed

    /** Inside: [feedWork] runs, so the next offer hands it again. */
    fun fed() = feed.store(IDLE)

    /**
     * The connection, at its close point with [end]: no offer is taken any more, and what is queued is dropped, counted,
     * by whoever leaves last, here or an offer still inside; then the memory goes.
     */
    fun close(end: ConnEnd): Closing {
        if (!life.compareAndSet(QueueLife.Open, QueueLife.Closed(end))) return Closing.Already
        while (true) {
            val seen = inside.load()
            if (inside.compareAndSet(seen, seen or CLOSED)) {
                if (seen == 0) drop()
                return Closing.Now
            }
        }
    }

    /** An offer leaves; the last one out of a closed queue drops it. The count and the closed mark are one word. */
    private fun leave() {
        if (inside.decrementAndFetch() == CLOSED) drop()
    }

    /** Once, after the close with nobody inside: the queued datagrams are counted as dropped, and every slot's memory goes. */
    private fun drop() {
        if (!freed.compareAndSet(KEPT, FREED)) return
        when (val now = parts.load()) {
            is QueueParts.Unmade -> Unit
            is QueueParts.Made -> {
                while (true) {
                    when (now.ring.take()) {
                        is DatagramSlot -> {
                            held.decrementAndFetch().let { }
                            counts.datagramDroppedAtClose()
                        }
                        is Head.Empty -> break
                    }
                }
                now.slots.freeAll()
            }
        }
    }

    private fun made(): QueueParts.Made {
        when (val now = parts.load()) {
            is QueueParts.Made -> return now
            is QueueParts.Unmade -> Unit
        }
        val fresh = QueueParts.Made(DatagramRing(bound * RING_LAPS), DatagramSlots(bound + slotSlack))
        return if (parts.compareAndSet(QueueParts.Unmade, fresh)) fresh else made()
    }

    private enum class Admission { Out, In, Contended }

    private companion object {
        const val CLOSED = 1 shl 30
        const val IDLE = 0
        const val QUEUED = 1
        const val KEPT = 0
        const val FREED = 1
        const val LOW_WATER_DIVISOR = 2
        const val PATIENCE = 64

        /** The ring is this many times the bound, so a put waits on a taker only a whole bound of datagrams behind it. */
        const val RING_LAPS = 2

        const val SLOT_SLACK = 64
    }
}
