@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.LaneWake
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/**
 * Bytes the carrier owns, written at the end and read from the front: `[readAt, writeAt)` is unread. Grows by moving
 * the unread bytes into a larger buffer (doubling, up to [bound] unread), and frees what it held at [close]. Lane only.
 */
internal class Growable(
    private val factory: BufferFactory,
    initial: Int,
    /** The most unread bytes it may hold. */
    val bound: Long,
) {
    var buffer: PlatformBuffer = factory.allocate(initial.bytes)
        private set
    var readAt: Int = 0
    var writeAt: Int = 0

    val unread: Int get() = writeAt - readAt

    /**
     * Room for [bytes] more at [writeAt]: moves the unread bytes to the front, or into a larger buffer. False when the
     * unread bytes would pass [bound].
     */
    fun ensure(bytes: Int): Boolean {
        if (buffer.capacity - writeAt >= bytes) return true
        val keep = unread
        if (keep.toLong() + bytes > bound) return false
        var size = buffer.capacity
        while (size - keep < bytes) size = if (size >= Int.MAX_VALUE / 2) Int.MAX_VALUE else size * 2
        val next = factory.allocate(size.bytes)
        if (keep > 0) {
            buffer.position(readAt)
            buffer.setLimit(writeAt)
            next.write(buffer)
        }
        buffer.freeNativeMemory()
        buffer = next
        readAt = 0
        writeAt = keep
        return true
    }

    /** The buffer positioned for writing at [writeAt] up to its capacity. Call [wrote] after. */
    fun writeView(): PlatformBuffer {
        buffer.setLimit(buffer.capacity)
        buffer.position(writeAt)
        return buffer
    }

    /** Records what was written since [writeView]. */
    fun wrote() {
        writeAt = buffer.position()
    }

    /** The buffer positioned for reading `[readAt, writeAt)`. Call [read] after. */
    fun readView(): PlatformBuffer {
        buffer.setLimit(writeAt)
        buffer.position(readAt)
        return buffer
    }

    /** Records what was read since [readView]; empty resets to the front. */
    fun read() {
        readAt = buffer.position()
        if (readAt == writeAt) clear()
    }

    fun clear() {
        readAt = 0
        writeAt = 0
    }

    fun close() {
        buffer.freeNativeMemory()
        clear()
    }
}

/**
 * Buffers for slices a machine keeps past its call, recycled: a released one goes back on a lock-free stack (any thread
 * pushes, the lane alone pops, so no ABA), and the lane takes from it before allocating. Steady state allocates nothing.
 */
internal class KeptPool(
    private val factory: BufferFactory,
    /** The lane's wake, for a credit handed back when a slice kept with one is released. */
    private val wake: LaneWake,
) {
    private val free = AtomicReference<PooledKept?>(null)
    private val closed = AtomicInt(0)

    /** Bytes `[from, from + length)` of [source] copied into a recycled buffer, as one run of [ByteSegments]. Lane only. */
    fun copyOf(
        source: ReadBuffer,
        from: Int,
        length: Int,
    ): ByteSegments = copyOf(source, from, length, Uncounted)

    /** As [copyOf], and its release adds [length] to [credit] and wakes the lane. Lane only. */
    fun copyOf(
        source: ReadBuffer,
        from: Int,
        length: Int,
        credit: Credit,
    ): ByteSegments {
        val node = pop(length) ?: PooledKept(this, factory.allocate(maxOf(length, MIN_BYTES).bytes))
        val into = node.store
        into.resetForWrite()
        val limit = source.limit()
        val position = source.position()
        source.setLimit(from + length)
        source.position(from)
        into.write(source)
        source.setLimit(limit)
        source.position(position)
        into.setLimit(length)
        into.position(0)
        node.lent(credit)
        return byteSegmentsOfRun(into, node.runRelease)
    }

    private fun pop(length: Int): PooledKept? {
        while (true) {
            val head = free.load() ?: return null
            if (free.compareAndSet(head, head.next)) {
                head.next = null
                if (head.store.capacity >= length) return head
                head.store.freeNativeMemory()
                return null
            }
        }
    }

    /** Hands [bytes] back to [credit], unless the slice was kept without one. Any thread. */
    fun credit(
        credit: Credit,
        bytes: Int,
    ) {
        if (credit !== Uncounted) credit.released(bytes.bytes, wake)
    }

    fun push(node: PooledKept) {
        while (true) {
            val head = free.load()
            node.next = head
            if (free.compareAndSet(head, node)) break
        }
        // Released after the pool closed (a receiver draining after the end): free it here, not on a dead stack.
        if (closed.load() == 1) freeAll()
    }

    /** Frees every pooled buffer now and each one released later. Lane only. */
    fun close() {
        closed.store(1)
        freeAll()
    }

    private fun freeAll() {
        var node = free.exchange(null)
        while (node != null) {
            node.store.freeNativeMemory()
            node = node.next
        }
    }

    private companion object {
        const val MIN_BYTES = 256

        /** What a slice kept without a credit counts to: never read. */
        val Uncounted = Credit()
    }
}

/** A recycled kept slice: released exactly once, from any thread. */
internal class PooledKept(
    private val pool: KeptPool,
    val store: PlatformBuffer,
) {
    var next: PooledKept? = null

    /** Made once per node: a lend through it allocates nothing. */
    val runRelease = RunRelease { release() }
    private val held = AtomicInt(0)

    private lateinit var credit: Credit

    fun lent(to: Credit) {
        credit = to
        held.store(1)
    }

    fun release() {
        if (!held.compareAndSet(1, 0)) return
        // Read before the push: once pushed, the lane may lend this node again.
        val to = credit
        val bytes = store.limit()
        pool.push(this)
        pool.credit(to, bytes)
    }
}
