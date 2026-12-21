@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.chunk.PoolBackedMemory
import kotlin.concurrent.atomics.AtomicReference

/**
 * The memory every stream pipe of one connection stages its joined frames in. Each stream's reads stage over their factory; a factory
 * that is not a pool made a [BufferPool] of its own for every stream (about 5 KB of slots and counters an exchange). One connection
 * has one: made when its first stream asks, shared by all its streams, kept to [MAX_KEPT] idle buffers, and emptied when the
 * connection ends. A factory that already is a pool, or is backed by one, is used as it is and nothing is made.
 *
 * Owner: the connection ([ended] is its end). A buffer taken goes back to this pool when the read that took it is done, on any
 * thread; what a stream still holds when the connection ends goes back after [ended] and is dropped by the pool's cap or freed with
 * the stream, never read by another stream (a buffer is handed out only after it was given back).
 */
internal class PipeMemory(
    injected: BufferFactory,
) {
    private val shared: Shared? = if (injected is BufferPool || injected is PoolBackedMemory) null else Shared(injected)

    /** What the stream pipes of this connection are given as their memory. */
    val factory: BufferFactory = shared ?: injected

    /** The connection ended: what the pool keeps idle goes back to the factory. */
    fun ended() {
        shared?.trim()
    }

    /** The idle buffers kept right now, as the pool counts them: what an idle connection holds. */
    fun keptBuffers(): Int = shared?.kept() ?: 0

    private class Shared(
        private val injected: BufferFactory,
    ) : BufferFactory by injected,
        PoolBackedMemory {
        private val made = AtomicReference<BufferPool?>(null)

        override val pool: BufferPool
            get() {
                made.load()?.let { return it }
                val fresh = BufferPool(ThreadingMode.MultiThreaded, MAX_KEPT, STAGING_BYTES, injected)
                return if (made.compareAndSet(null, fresh)) fresh else made.load() ?: fresh
            }

        fun trim() {
            made.load()?.trim()
        }

        fun kept(): Int = made.load()?.stats()?.currentPoolSize ?: 0
    }

    companion object {
        /** The most idle buffers a connection keeps: joins of frames that span reads, one at a time per stream reading. */
        const val MAX_KEPT = 4
        private val STAGING_BYTES = 4.KiB
    }
}
