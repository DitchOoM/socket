@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Pool
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.conn.RestRoom
import com.ditchoom.quic.quiche.core.conn.RestSeat
import com.ditchoom.quic.quiche.isProcessNetworkFactory
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What an idle read slot holds: nothing, a read's unused buffer ([IdleBuffer]), or, for one connection's own slot, that the connection ended. */
internal sealed interface Idle {
    data object Empty : Idle

    data object Closed : Idle
}

/** A read's buffer, a stream's while it reads and an idle slot's between two: the slots compare it, so it is one object for its life. */
internal class IdleBuffer(
    buffer: PlatformBuffer,
) : ReadStorage.Live(buffer),
    Idle

/**
 * The read buffers the process keeps for the next stream's first read, not one per connection: a connection that finished
 * its streams holds none, so a server's or a phone's idle connections cost nothing for reads. A read that ended without
 * handing its buffer to its caller (the stream finished or was reset) leaves it here ([IdleRead.keep]); the next stream to
 * start, on any connection, takes it ([IdleRead.take]) and so allocates nothing, where handing it back to a pooled factory
 * would allocate a node. At most [SLOTS] are kept: a buffer left when all are taken is freed. What rests here is at most what
 * the process once had reading at the same moment (a buffer is parked only after a read held it), and never more than [SLOTS]
 * times the idle read size.
 *
 * Why 256 and not 4: with 64 or 256 connections each opening a stream a request, four slots missed on 1.3 to 1.7 reads in
 * every request, each a 64 KiB direct allocation and free (2.2 GB/s of them at 25,000 requests a second); sixteen on 0.7 to 1.4,
 * sixty-four on 0.03 (64 connections) and 0.65 (256), and 256 on under 0.01 (docs/perf-log.md, 2026-12-12).
 */
@Pool
internal class IdleReadBank(
    slotBits: Int = SLOT_BITS,
    private val cells: IdleCells = AtomicIdleCells(slotsOf(slotBits)),
) {
    /** The slot count is a power of two by construction: two to the [slotBits], within the bits an index has. */
    private val slotCount = slotsOf(slotBits)

    /** Where [park] starts, so parks spread over the slots instead of meeting at one. */
    private val turn = AtomicInt(0)

    /** The slot of the latest park: [claim] starts there, so one buffer going round costs one look, not a scan of every slot. */
    private val latest = AtomicInt(0)

    /** The first kept buffer this thread takes out of a slot, scanning on from the latest park; [Idle.Empty] when none holds [capacity]. */
    fun claim(capacity: Int): Idle {
        val first = latest.load()
        for (i in 0 until slotCount) {
            val at = (first + i) and (slotCount - 1)
            val kept = cells.load(at)
            if (kept is IdleBuffer && cells.compareAndSet(at, kept, Idle.Empty)) {
                if (kept.buffer.capacity >= capacity) return kept
                kept.buffer.freeNativeMemory()
            }
        }
        return Idle.Empty
    }

    /** Parks [unused] in a free slot; false when every slot is taken. */
    fun park(unused: IdleBuffer): Boolean {
        val first = turn.fetchAndAdd(1)
        for (i in 0 until slotCount) {
            val at = (first + i) and (slotCount - 1)
            if (cells.compareAndSet(at, Idle.Empty, unused)) {
                latest.store(at)
                return true
            }
        }
        return false
    }

    /** How many buffers the bank keeps now: at most the slot count. Read by a test that accounts for them by name. */
    fun held(): Int {
        var n = 0
        for (at in 0 until slotCount) if (cells.load(at) is IdleBuffer) n++
        return n
    }

    /** Frees every buffer kept, for a process or test that wants its direct memory back; later reads allocate again. */
    fun drain() {
        for (at in 0 until slotCount) {
            val kept = cells.exchange(at, Idle.Empty)
            if (kept is IdleBuffer) kept.buffer.freeNativeMemory()
        }
    }

    companion object {
        /** The bank keeps 2 to the [SLOT_BITS] buffers. */
        const val SLOT_BITS = 8
        const val SLOTS = 1 shl SLOT_BITS
        private const val MAX_SLOT_BITS = 30

        private fun slotsOf(slotBits: Int) = 1 shl slotBits.coerceIn(0, MAX_SLOT_BITS)

        /** The one bank of the process. */
        val process = IdleReadBank()
    }
}

/** The bank's slots: each holds [Idle.Empty] or a kept buffer. A seam so a test can pause a thread between a load and its swap. */
internal interface IdleCells {
    fun load(at: Int): Idle

    fun compareAndSet(
        at: Int,
        expected: Idle,
        new: Idle,
    ): Boolean

    fun exchange(
        at: Int,
        new: Idle,
    ): Idle
}

@Pool
internal class AtomicIdleCells(
    size: Int,
) : IdleCells {
    private val slots = AtomicArray(Array<Idle>(size) { Idle.Empty })

    override fun load(at: Int): Idle = slots.loadAt(at)

    override fun compareAndSet(
        at: Int,
        expected: Idle,
        new: Idle,
    ) = slots.compareAndSetAt(at, expected, new)

    override fun exchange(
        at: Int,
        new: Idle,
    ): Idle = slots.exchangeAt(at, new)
}

/**
 * Where a connection's idle read buffers are between two reads. Those of the process's network factory, every connection's default,
 * are the process's ([IdleReadBank]). A connection of a factory of its own keeps one while its reads keep coming, so the loop does
 * not allocate for each; it goes back to that factory once nothing was read for a while ([com.ditchoom.quic.quiche.core.conn.ReadsAtRest]),
 * so an idle connection holds none, and it is never handed to another connection.
 */
@Published
internal class IdleRead {
    private val own = AtomicReference<Idle>(Idle.Empty)

    /** The connection's place on its loop's list of those that keep a buffer. */
    val seat = RestSeat { free(claimOwn(0)) }

    /** Any thread: a kept buffer when one holds [capacity] bytes, else a new one from [factory]; limited to [capacity]. */
    fun take(
        capacity: Int,
        factory: BufferFactory,
    ): IdleBuffer {
        val into =
            when (val claimed = if (isProcessNetworkFactory(factory)) IdleReadBank.process.claim(capacity) else claimOwn(capacity)) {
                is IdleBuffer -> claimed
                is Idle.Empty, is Idle.Closed -> IdleBuffer(factory.allocate(capacity.bytes))
            }
        // A pooled factory may return a larger buffer than asked for; the read asks for the chunk, not the buffer.
        into.buffer.position(0)
        into.buffer.setLimit(capacity)
        return into
    }

    /** Any thread: [unused], which [factory] made, is kept for a next read, or freed when there is no room for it or the connection ended. */
    fun keep(
        unused: IdleBuffer,
        factory: BufferFactory,
    ) {
        if (!isProcessNetworkFactory(factory)) {
            if (!own.compareAndSet(Idle.Empty, unused)) return unused.buffer.freeNativeMemory()
            // Kept before the seat is listed: a tick between the two finds the buffer. With the loop's places taken it goes back at once.
            if (seat.read() == RestRoom.Full) free(claimOwn(0))
            return
        }
        if (own.load() is Idle.Closed) return unused.buffer.freeNativeMemory()
        val held = uncounted(unused)
        if (!IdleReadBank.process.park(held)) held.buffer.freeNativeMemory()
    }

    /** A buffer an observing connection's seat counted moves to the bank uncounted: the seat tells it given back now. */
    private fun uncounted(unused: IdleBuffer): IdleBuffer =
        BufferSeat.unseated(unused.buffer).let { if (it === unused.buffer) unused else IdleBuffer(it) }

    /** Inside, once the connection ended: frees what it keeps, and every later [keep] frees its buffer. */
    fun close() = free(own.exchange(Idle.Closed))

    private fun free(idle: Idle) {
        when (idle) {
            is IdleBuffer -> idle.buffer.freeNativeMemory()
            is Idle.Empty, is Idle.Closed -> Unit
        }
    }

    private fun claimOwn(capacity: Int): Idle {
        val kept = own.load()
        if (kept !is IdleBuffer || !own.compareAndSet(kept, Idle.Empty)) return Idle.Empty
        if (kept.buffer.capacity >= capacity) return kept
        kept.buffer.freeNativeMemory()
        return Idle.Empty
    }
}
