@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.core.observe.Pool
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a stash took the buffer, or it must go back to the pool. */
internal enum class Stashed { Kept, Full }

/**
 * A connection's few buffers kept between its streams' takes: a stream that gives its buffer back and takes one again
 * a message later finds it here, not through the process pool's shared counters, and the pool's own bound on idle
 * buffers (a count, shared by every connection) is not met by a thousand streams that trade small messages. The sweep
 * ([StashSweep]) returns what is kept to the pool once the connection has been quiet, so an idle connection holds none.
 * Each slot holds one buffer or [Vacant]; any thread, lock-free. A buffer is kept by at most one slot, and taken by
 * one caller, whose compare-and-set moved it out.
 */
@Pool
internal class StashSlots(
    count: Int,
) {
    private val held = AtomicArray<Any>(count) { Vacant }

    /** A buffer of at least [size] bytes, or what [miss] makes. */
    inline fun <R> take(
        size: Int,
        hit: (PlatformBuffer) -> R,
        miss: () -> R,
    ): R {
        for (slot in 0 until count()) {
            val now = at(slot)
            if (now is PlatformBuffer && now.capacity >= size && swap(slot, now, Vacant)) return hit(now)
        }
        return miss()
    }

    fun count(): Int = held.size

    fun at(slot: Int): Any = held.loadAt(slot)

    fun swap(
        slot: Int,
        from: Any,
        to: Any,
    ): Boolean = held.compareAndSetAt(slot, from, to)

    /** Keeps [buffer] in a slot with nothing in it, or says it is [Stashed.Full]. */
    fun keep(buffer: PlatformBuffer): Stashed {
        for (slot in 0 until count()) {
            if (held.compareAndSetAt(slot, Vacant, buffer)) return Stashed.Kept
        }
        return Stashed.Full
    }

    /** Hands every kept buffer to [release], once each. */
    inline fun drain(release: (PlatformBuffer) -> Unit): Int {
        var taken = 0
        for (slot in 0 until count()) {
            val now = at(slot)
            if (now is PlatformBuffer && swap(slot, now, Vacant)) {
                release(now)
                taken++
            }
        }
        return taken
    }

    companion object {
        /** The slot with nothing in it. */
        val Vacant: Any = Any()
    }
}

/**
 * What a connection keeps between its streams' takes. The connection is the line memory does not cross unwiped: what is
 * kept here was last used by this connection, and what the shared pool lends in is wiped before a stream may read it
 * ([EdgePool.takeReadable]).
 */
@Pool
internal class StreamStash(
    count: Int,
) {
    val slots = StashSlots(count)

    /** Where what is kept goes at the end: the pool it came from, once there is one. Set once, before anything is kept. */
    private var release: (PlatformBuffer) -> Unit = { it.freeIfNeeded() }

    fun returnsTo(pool: (PlatformBuffer) -> Unit) {
        if (slots.count() > 0) release = pool
    }

    /** Whether a stream took or kept a buffer since [quiet] last asked. */
    private val busy = AtomicInt(0)

    private val closed = AtomicInt(0)

    /** The connection is not ended: a buffer may be kept. */
    fun open(): Boolean = closed.load() == 0

    /** Any thread: a take or a keep happened. */
    fun touched() {
        if (busy.load() == 0) busy.store(1)
    }

    /** Loop: whether nothing was taken or kept since the last call. */
    fun quiet(): Boolean = busy.exchange(0) == 0

    fun isEmpty(): Boolean {
        for (slot in 0 until slots.count()) if (slots.at(slot) !== StashSlots.Vacant) return false
        return true
    }

    /** The connection ended: what is kept is freed, and nothing is kept after. */
    fun close() {
        closed.store(1)
        freeAll()
    }

    /** After a keep that raced the close: whatever it left is freed too. */
    fun freeAll() {
        slots.drain { release(it) }
    }

    companion object {
        /** A stash of no slots: a pool whose connection is a test's keeps nothing. */
        val Off = StreamStash(0)

        /** Slots: 256 buffers, 16 MiB at most, and only while the connection is busy and what it has taken at once is that many. */
        const val SLOTS = 256
    }
}
