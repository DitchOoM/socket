@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.DropReason
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Whether the loop is inside this connection in the current pass, and what it is there for. */
internal enum class LoopHold {
    Out,

    /** Inside, serving. */
    In,

    /**
     * Inside, its serve done: what it wrote waits in the batch, this pass's or, refused by a full socket, the one kept
     * until the socket is writable; the loop leaves once all of it was sent or dropped.
     */
    Sending,

    /** [Sending], with the connection's close in the batch: once it is sent or dropped the loop serves the connection again, which ends it. */
    SendingClose,
}

/**
 * Memory a datagram that arrives while a caller is inside is copied into, made once for its place in [CopySlots], and
 * the [fill] that says what it holds now.
 */
internal class CopySlot(
    val index: Int,
    val bytes: NativeBytes,
    val memory: CopyMemory,
    slots: CopySlots,
) : CopyPlace,
    CopyTake {
    val fill = CopyFill()

    /** The work that hands this slot's datagram to quiche, made once: a slot is in at most one connection's inbox at a time. */
    val work = SlotRecv(slots, this)
}

/** What a [CopySlot] holds now: the datagram's length, where it came from and on which socket. Only the slot's holder touches it. */
@Confined
internal class CopyFill {
    var length = 0
        private set
    var from = NO_SOURCE
        private set
    var on = SocketTicket.FIRST
        private set

    fun filled(
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ) {
        this.length = length
        this.from = from
        this.on = on
    }
}

/** How the loop gives quiche a datagram: [Direct]ly, holding the connection, or as a [Copy] run inside, in order. */
internal enum class Reach { Direct, Copy }

/** What [Ingress.copy] made: work that hands the copy to quiche from inside, or nothing (no memory was free). */
internal sealed interface Copy {
    data object Dropped : Copy
}

/** Work that hands a copied datagram to quiche from inside. */
internal sealed class CopiedWork :
    ConnWork(),
    Copy

/**
 * Datagrams in: the only file that hands quiche a datagram. The thread inside hands it over at once; a datagram that
 * reaches the loop while a caller is inside is copied into a slot its loop's connections share ([CopySlots], made once
 * and reused; past their cap, into memory from the caller's factory) and runs as work, on that caller before it leaves
 * or else on the loop.
 * While a copy waits to run, every later datagram is copied behind it, so quiche reads them in the order they arrived.
 */
@Published
internal class Ingress(
    private val q: QuicheConnRef,
    private val shared: LoopMemory,
    private val factory: BufferFactory,
    private val counts: ConnCounts,
    private val clock: LoopClock,
) {
    /** Copies made and not yet read by quiche or dropped: the loop makes them, the thread inside runs them. */
    private val queued = AtomicInt(0)

    /**
     * Loop thread, with [hold] as the loop has the connection: a datagram goes to quiche directly only when the loop holds
     * it and no copy made earlier still waits to be read; otherwise it is copied behind.
     */
    fun reach(hold: LoopHold): Reach =
        when (hold) {
            LoopHold.In, LoopHold.Sending, LoopHold.SendingClose -> if (queued.load() > 0) Reach.Copy else Reach.Direct
            LoopHold.Out -> Reach.Copy
        }

    /** Inside: a copy was read by quiche. */
    fun copyRead() {
        queued.decrementAndFetch()
    }

    /** Inside, as the connection ends: a queued copy is let go unread. */
    fun copyGone() {
        queued.decrementAndFetch()
    }

    /** Loop thread: a copy the work queue refused, the connection having ended, is dropped unread and counted. */
    fun copyRefused() {
        queued.decrementAndFetch()
        counts.datagramDropped()
    }

    /**
     * Inside: quiche reads the datagram of [length] bytes at the start of [bytes] now, as [info] describes it. It is
     * recorded at the time quiche reads it, which its acknowledgements' round trips are measured to, read from [clock]: a
     * slow host reaches quiche well after its socket read, and a replay delivers the datagram at the recorded time.
     */
    fun direct(
        bytes: NativeBytes,
        length: Int,
        info: QuicheRecvInfo,
        flight: ConnFlight,
    ): Fed {
        flight.datagramIn(clock.now(), bytes, 0, length)
        val read = q.api.connRecv(q.handle, bytes.address, length, info)
        return if (read >= 0 || read == QUICHE_ERR_DONE) Fed.Taken else Fed.Refused
    }

    /** Inside: a datagram of [length] bytes [from] an address the connection does not follow is dropped, and recorded. */
    fun refused(
        length: Int,
        from: PathKey,
        flight: ConnFlight,
    ) {
        counts.datagramDropped(DropReason.TooManyPeerAddresses)
        flight.dropped(clock.now(), DropWhy.TooManyPeerAddresses, length, from.family, from.port, from.hi, from.lo)
    }

    /** Loop thread, when [reach] says so: copies the datagram that came [from] on socket [on] into work for the thread inside. */
    fun copy(
        bytes: NativeBytes,
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ): Copy {
        when (val slot = shared.slots.take()) {
            is CopySlot -> {
                slot.bytes.copyFrom(bytes, 0, 0, length)
                slot.fill.filled(length, from, on)
                counts.datagramCopied()
                queued.incrementAndFetch()
                return slot.work
            }
            is CopyTake.Empty, is CopyTake.NoMemory -> return fresh(bytes, length, from, on)
        }
    }

    /**
     * Past the loop's [CopySlots.cap] slots, or when a slot's memory cannot be made: the datagram is copied into memory
     * of its own from the connection's factory, made here and freed by whoever runs it, so each such copy allocates on
     * the loop and frees on the thread inside. Freed into the network factory's pool, that free allocates a node of the
     * pool's free list (24 B) while the pool holds fewer than its cap, until buffer's pool releases without allocating.
     */
    private fun fresh(
        bytes: NativeBytes,
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ): Copy =
        when (val fresh = NativeBytes.of(factory.allocate(length.bytes))) {
            is Addressed.Native -> {
                fresh.bytes.copyFrom(bytes, 0, 0, length)
                counts.datagramCopied()
                queued.incrementAndFetch()
                FreshRecv(fresh.bytes, length, from, on)
            }
            is Addressed.NotAddressable -> {
                counts.datagramDropped(DropReason.NoMemoryForCopy)
                Copy.Dropped
            }
        }

    /** A datagram copied into memory of its own, because every slot was in use. */
    private inner class FreshRecv(
        private val bytes: NativeBytes,
        private val length: Int,
        private val from: PathKey,
        private val on: SocketTicket,
    ) : CopiedWork() {
        override fun run(inside: Inside) {
            try {
                inside.receiveCopy(bytes, length, from, on)
            } finally {
                bytes.free()
            }
        }

        override fun gone(end: ConnEnd) = bytes.free()
    }
}

/** A datagram copied into a shared slot: whichever connection took the slot runs it, then gives the slot back. */
internal class SlotRecv(
    private val slots: CopySlots,
    private val slot: CopySlot,
) : CopiedWork() {
    override fun run(inside: Inside) {
        try {
            inside.receiveCopy(slot.bytes, slot.fill.length, slot.fill.from, slot.fill.on)
        } finally {
            slots.give(slot)
        }
    }

    override fun gone(end: ConnEnd) = slots.give(slot)
}

/** What a copy slot says it came from before it holds a datagram: no address. */
private val NO_SOURCE = PathKey(family = 0, port = 0, hi = 0L, lo = 0L)

/** What quiche did with a datagram: took or dropped it, or refused it, and then closes. */
internal enum class Fed { Taken, Refused }
