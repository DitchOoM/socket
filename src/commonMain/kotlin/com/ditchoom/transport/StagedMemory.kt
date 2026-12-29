package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PoolBackedMemory
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Something that is told when bytes cross from managed (garbage-collected) memory into native memory at a transport's edge.
 * A factory that implements it is told by every transport that takes one of its buffers: [StagedMemory] counts, and a
 * test's strict factory (`strictNoManagedCopies` in `:testkit`) throws, which fails the test at the first copy.
 */
@InternalSocketApi
interface BoundaryCopies {
    /** [bytes] were copied from a managed buffer into native staging memory. What this throws reaches the caller of the operation. */
    fun copied(bytes: Int)
}

/**
 * The memory of a transport whose injected factory is managed: the injected factory ([injected]) is honoured for what the
 * caller allocates, and everything native code reads or writes is staged in [BufferPool.io] runs. A managed factory
 * therefore works everywhere, and the cost is the copy at the boundary: every byte sent from a managed buffer is copied
 * into a native chunk (a native source copies as well, but that copy is the transport's own, not this one). The copy is
 * flagged, not hidden: [copiedBytes] counts it, the connection's observer is told once ([injected] named), and an
 * [injected] that is a [BoundaryCopies] (a test's strict factory) is told each time.
 *
 * Allocation delegates to [BufferPool.io] (native, so `allocatesNativeMemory` holds); this is the one place a transport
 * names the pool for a factory that cannot serve native code (CoreDefaultsCheck rule U allows it by file name).
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)
class StagedMemory(
    val injected: BufferFactory,
) : BufferFactory by BufferPool.io,
    BoundaryCopies,
    PoolBackedMemory {
    override val pool: BufferPool get() = BufferPool.io

    private val total = AtomicLong(0L)

    /** Bytes copied from managed buffers into native staging since this memory was made: the per-operation counter's total. */
    val copiedBytes: Long get() = total.load()

    override fun copied(bytes: Int) {
        total.addAndFetch(bytes.toLong()).let { }
        (injected as? BoundaryCopies)?.copied(bytes)
    }

    override fun toString(): String = "StagedMemory($injected over BufferPool.io)"
}

/** [this] when it can serve native code, else its [StagedMemory]: a managed factory works, with the boundary copy flagged. */
@InternalSocketApi
fun BufferFactory.stagedIfManaged(): BufferFactory = if (allocatesNativeMemory) this else StagedMemory(this)
