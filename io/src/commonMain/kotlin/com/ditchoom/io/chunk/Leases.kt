@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReleasedWhileInUse
import com.ditchoom.buffer.StrictBorrows
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentAfterScope
import com.ditchoom.sansio.EngineApi
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the process has lent now. A lease is a number: its slot's index in the low [INDEX_BITS] and, above them, which
 * lending of that slot it is. Ending a lease ends that number for good, so a stale one is refused even while its slot
 * lends other bytes. A slot is out only while a block runs, so a link that is never closed leaves nothing here.
 *
 * Lock-free. Slots are never removed: a stripe has at most about twice as many as blocks have ever run at once on it. Free slots wait in [STRIPES]
 * stacks, a link always using one, so links on different threads rarely meet; a stack's top carries a count that makes
 * its compare-and-set fail when the same slot left and came back meanwhile.
 */
@OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)
@EngineApi
class LeaseTable
    @InternalIoApi
    constructor(
        private val firstSlots: Int,
    ) {
        private class Slot(
            val index: Int,
            val stripe: Int,
        ) {
            /** The open lease, or [OVER]. Volatile: a lease ended on one thread is over on every other. */
            @Volatile
            var open = OVER

            /** The last lease this slot had. Written only by whoever holds the slot. */
            var last: Long = index.toLong()

            /** The lent bytes: set before [open] is, and emptied after [open] is [OVER]. */
            @Volatile
            var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

            /** Who lent them, asked by [retain] to hand them over. Set with [bytes]. */
            var keeper: LentKeeper = CopiesLent

            /** The next free slot's place in its stack (index + 1), 0 at the bottom. */
            @Volatile
            var below = 0

            /** Strict mode ([StrictBorrows]): reads of the lent bytes under way; an end that finds one is refused. */
            val pins = AtomicInt(0)
        }

        private val slots = AtomicReference<Array<Slot>>(emptyArray())
        private val free = Array(STRIPES) { AtomicLong(0) }
        private val links = AtomicInt(0)

        /** A link's stripe, given once. */
        fun stripe(): Int = links.fetchAndAdd(1) and (STRIPES - 1)

        /** Lends [bytes]; [end] ends it, once. [keeper] is asked when the block keeps them ([retain]). */
        fun lend(
            bytes: ReadBuffer,
            stripe: Int,
            keeper: LentKeeper = CopiesLent,
        ): Long {
            val slot = take(stripe)
            val lease = slot.last + (1L shl INDEX_BITS)
            slot.last = lease
            slot.bytes = bytes
            slot.keeper = keeper
            slot.open = lease
            return lease
        }

        /**
         * The unread bytes [lease] lends, kept past its block as segments the caller owns: the lender hands its memory over
         * when it can, and copies otherwise. The lease lends nothing more after. Throws [LentAfterScope] once it ended.
         */
        @InternalIoApi
        fun retain(lease: Long): ByteSegments {
            val slot = slots.load()[indexOf(lease)]
            val bytes = slot.bytes
            if (slot.open != lease) throw LentAfterScope()
            val kept = slot.keeper.keep(bytes)
            slot.bytes = ReadBuffer.EMPTY_BUFFER
            return kept
        }

        /** As [retain], added to [kept], when the lender hands its memory over; false, and the bytes stay lent, when it would copy them. */
        internal fun handOver(
            lease: Long,
            kept: MutableList<ByteSegments>,
        ): Boolean {
            val slot = slots.load()[indexOf(lease)]
            if (slot.open != lease) throw LentAfterScope()
            val keeper = slot.keeper
            if (keeper !is HandsOver || !keeper.handOverTo(kept)) return false
            slot.bytes = ReadBuffer.EMPTY_BUFFER
            return true
        }

        fun end(lease: Long) {
            val slot = slots.load()[indexOf(lease)]
            if (slot.open != lease) throw LentAfterScope()
            slot.open = OVER
            // Strict: over first, then looked: a read that pins after this sees it over, one that pinned before is seen here. A
            // refused end keeps the slot and its bytes out, so the read under way never meets the next lending's.
            if (StrictBorrows.enabled && slot.pins.load() != 0) {
                val failure = ReleasedWhileInUse("lent bytes")
                StrictBorrows.failed(failure)
                throw failure
            }
            slot.bytes = ReadBuffer.EMPTY_BUFFER
            slot.keeper = CopiesLent
            give(slot)
        }

        /** Throws [LentAfterScope] once [lease] ended. */
        @InternalIoApi
        fun check(lease: Long) {
            if (!isOpen(lease)) throw LentAfterScope()
        }

        /**
         * Runs [op] on the bytes [lease] lends; [LentAfterScope] once it ended. In strict mode ([StrictBorrows]) the lease is
         * pinned for [op]'s length, so an [end] on another thread meanwhile throws [ReleasedWhileInUse] instead of letting [op]
         * read bytes that went back. Off, one static load more than [bytes].
         */
        @InternalIoApi
        inline fun <R> use(
            lease: Long,
            op: (ReadBuffer) -> R,
        ): R {
            if (!StrictBorrows.enabled) return op(bytes(lease))
            pin(lease)
            try {
                return op(bytes(lease))
            } finally {
                unpin(lease)
            }
        }

        @PublishedApi
        internal fun pin(lease: Long) {
            slots
                .load()[indexOf(lease)]
                .pins
                .fetchAndAdd(1)
                .let { }
        }

        @PublishedApi
        internal fun unpin(lease: Long) {
            slots
                .load()[indexOf(lease)]
                .pins
                .fetchAndAdd(-1)
                .let { }
        }

        @InternalIoApi
        fun isOpen(lease: Long): Boolean = slots.load()[indexOf(lease)].open == lease

        /** The bytes [lease] lends. Throws [LentAfterScope] once it ended. */
        @InternalIoApi
        fun bytes(lease: Long): ReadBuffer {
            val slot = slots.load()[indexOf(lease)]
            // Taken before the look: a lease still open after it was these bytes' when they were taken.
            val bytes = slot.bytes
            if (slot.open != lease) throw LentAfterScope()
            return bytes
        }

        /** How many slots the table holds, out or free. */
        internal fun slotCount(): Int = slots.load().size

        /** How many leases are open now: a quiet table has none. */
        internal fun openCount(): Int = slots.load().count { it.open != OVER }

        private fun indexOf(lease: Long): Int = (lease and INDEX_MASK).toInt()

        private fun take(stripe: Int): Slot {
            val top = free[stripe]
            while (true) {
                val seen = top.load()
                val place = (seen and LOW_32).toInt()
                if (place == 0) {
                    grow(stripe)
                    continue
                }
                val slot = slots.load()[place - 1]
                if (top.compareAndSet(seen, next(seen, slot.below))) return slot
            }
        }

        private fun give(slot: Slot) {
            val top = free[slot.stripe]
            while (true) {
                val seen = top.load()
                slot.below = (seen and LOW_32).toInt()
                if (top.compareAndSet(seen, next(seen, slot.index + 1))) return
            }
        }

        /** A stack's next top: [place], with the count in the high half moved on. */
        private fun next(
            seen: Long,
            place: Int,
        ): Long = (((seen ushr 32) + 1) shl 32) or place.toLong()

        /** Doubles [stripe]'s slots: its own, not the table's, or the first block on each of the stripes would double it. */
        private fun grow(stripe: Int) {
            val now = slots.load()
            val added = maxOf(firstSlots, now.count { it.stripe == stripe })
            if (now.size + added > INDEX_MASK) throw TooManyLeases()
            val grown = Array(now.size + added) { if (it < now.size) now[it] else Slot(it, stripe) }
            // Lost to another stripe's growth: look again, for this one's may have grown too.
            if (slots.compareAndSet(now, grown)) for (i in now.size until grown.size) give(grown[i])
        }

        private companion object {
            const val INDEX_BITS = 20
            const val INDEX_MASK = (1L shl INDEX_BITS) - 1
            const val STRIPES = 16
            const val LOW_32 = 0xFFFF_FFFFL

            /** No lease: what a slot holds while it lends nothing. No lease is ever this, because lendings count from one. */
            const val OVER = 0L
        }
    }

/** Half a million blocks hold lent bytes at once: they are not ending. */
internal class TooManyLeases : IllegalStateException()

/** The process's. */
@EngineApi val Leases: LeaseTable = LeaseTable(firstSlots = 16)

/** What lent bytes come from, asked to keep them past their block ([LeaseTable.retain]). */
@EngineApi
fun interface LentKeeper {
    /** [bytes]' unread bytes as segments the caller owns: handed over in place when this can, else copied. Moves past them. */
    fun keep(bytes: ReadBuffer): ByteSegments
}

/** A lender that hands its memory over when it can. */
internal interface HandsOver : LentKeeper {
    /** Adds the unread bytes of what it lent to [kept] as they are; false, and nothing changes, when [keep] would copy them. */
    fun handOverTo(kept: MutableList<ByteSegments>): Boolean
}

/**
 * A lender that cannot hand its memory over: the kept bytes are a copy in memory of the link's injected factory, and closing the segments gives
 * that back. A factory that answers far more than was asked (a pool of 64 KiB runs, for a message of 100 bytes) has several copies put into
 * one buffer, or an app that keeps small pieces would hold a run for each. One reader at a time.
 */
internal class CopiesInto(
    private val memory: BufferFactory,
) : LentKeeper {
    private var last: LastRun = LastRun.Nothing

    private sealed interface LastRun {
        data object Nothing : LastRun

        class Of(
            val run: SharedRun,
        ) : LastRun
    }

    override fun keep(bytes: ReadBuffer): ByteSegments {
        val copy = room(bytes.remaining())
        copy.write(bytes)
        copy.resetForRead()
        return byteSegmentsOfChunk(copy)
    }

    private fun room(size: Int): PlatformBuffer {
        val now = last
        if (now is LastRun.Of) {
            val at = now.run.next(size)
            if (at != SharedRun.NONE) return now.run.part(at, size)
        }
        val whole = memory.allocate(size.bytes)
        if (size > whole.capacity / 2) return whole
        val run = SharedRun(whole, size)
        last = LastRun.Of(run)
        return run.part(0, size)
    }
}

/** A lender that cannot hand its memory over and has no factory of its own: the kept bytes are a copy, in a heap buffer. */
internal val CopiesLent: LentKeeper =
    LentKeeper { bytes ->
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        copy.write(bytes)
        copy.resetForRead()
        byteSegmentsOfChunk(copy)
    }
