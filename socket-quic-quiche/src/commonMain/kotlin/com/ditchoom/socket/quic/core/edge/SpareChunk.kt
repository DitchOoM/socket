@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.core.observe.Queue
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/**
 * The one chunk a send queue keeps aside: the loop puts a chunk it freed here, the sender takes it for its next, so a
 * busy stream's chunks cycle between the two without the process pool, and without a wipe, as they never leave the
 * stream. The sweep and the queue's end give it back to the pool, wiped. Lock-free: a chunk is in one place, moved by
 * compare-and-set. A value class, so a stream pays for the one atomic and no wrapper.
 */
@Queue
@JvmInline
internal value class SpareChunk private constructor(
    private val held: AtomicReference<Any>,
) {
    constructor() : this(AtomicReference<Any>(Nothing))

    /** The sender: the spare when it is at least [wanted] bytes, ready to be written from zero, else what [miss] makes. */
    inline fun take(
        wanted: Int,
        miss: () -> PlatformBuffer,
    ): PlatformBuffer {
        val kept = peek()
        if (kept is PlatformBuffer && kept.capacity >= wanted && swapOut(kept)) return kept.also { it.resetForWrite() }
        return miss()
    }

    fun peek(): Any = held.load()

    fun swapOut(kept: PlatformBuffer): Boolean = held.compareAndSet(kept, Nothing)

    /** [chunk], written up to [used], is the spare, if there is none and it is small; else it goes back to the pool. */
    fun keep(
        pool: StreamMemory,
        chunk: PlatformBuffer,
        used: Int,
    ) {
        if (chunk.capacity <= SPARE_MOST && held.load() === Nothing && held.compareAndSet(Nothing, chunk)) return
        pool.giveBack(chunk, used)
    }

    /** The spare, if any, goes back to the pool, wiped: its holder cannot say how far it was written. */
    fun release(pool: StreamMemory) {
        val was = held.load()
        if (was is PlatformBuffer && held.compareAndSet(was, Nothing)) pool.giveBack(was, was.capacity)
    }

    /** The queue ended: the spare goes back, and none is kept after. */
    fun close(pool: StreamMemory) {
        val was = held.exchange(Closed)
        if (was is PlatformBuffer) pool.giveBack(was, was.capacity)
    }
}

private object Nothing

private object Closed

/** The largest chunk kept aside: a bulk write's chunk is the queue's whole bound, a small stream's a few KiB. */
private const val SPARE_MOST = 4 * OUTBOX_COPY_CHUNK
