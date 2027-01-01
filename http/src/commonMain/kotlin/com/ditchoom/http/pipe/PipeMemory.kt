@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.http.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.io.chunk.keepNothing
import kotlin.concurrent.atomics.AtomicInt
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
    /** Who makes the pool the pipes stage in: the factory itself when it is one, else this connection's own, made at its first take. */
    private sealed interface Source {
        val factory: BufferFactory

        fun trim()

        fun end()

        fun kept(): Int

        class Given(
            override val factory: BufferFactory,
        ) : Source {
            override fun trim() = Unit

            override fun end() = Unit

            override fun kept(): Int = 0
        }

        class Own(
            private val shared: Shared,
        ) : Source {
            override val factory: BufferFactory get() = shared

            override fun trim() = shared.trim()

            override fun end() = shared.end()

            override fun kept(): Int = shared.kept()
        }
    }

    private val source: Source =
        if (injected is BufferPool || injected is PoolBackedMemory) Source.Given(injected) else Source.Own(Shared(injected))

    /** What the stream pipes of this connection are given as their memory. */
    val factory: BufferFactory get() = source.factory

    private val open = AtomicInt(0)

    /** A stream's pipe was made. */
    fun streamOpened() {
        open.fetchAndAdd(1).let { }
    }

    /**
     * A stream's pipe is done (its handler returned, its response was closed): when it was the connection's last, what the pool keeps
     * idle goes back to the factory, so a connection with nothing open holds no buffer. The pool itself stays for the connection
     * (a buffer taken from it must go back to it, so it cannot be swapped for another while one may be out).
     */
    fun streamClosed() {
        if (open.fetchAndAdd(-1) == 1) source.trim()
    }

    /** The connection ended: what the pool keeps idle goes back to the factory. */
    fun ended() {
        source.end()
    }

    /** The idle buffers kept right now, as the pool counts them: what an idle connection holds. */
    fun keptBuffers(): Int = source.kept()

    private sealed interface Made {
        object Not : Made

        class Yes(
            val pool: BufferPool,
        ) : Made
    }

    private class Shared(
        private val injected: BufferFactory,
    ) : BufferFactory by injected,
        PoolBackedMemory {
        private val made = AtomicReference<Made>(Made.Not)

        override val pool: BufferPool
            get() {
                val now = made.load()
                if (now is Made.Yes) return now.pool
                val fresh = Made.Yes(BufferPool(ThreadingMode.MultiThreaded, MAX_KEPT, STAGING_BYTES, injected))
                return if (made.compareAndSet(now, fresh)) fresh.pool else (made.load() as Made.Yes).pool
            }

        /** Once: a buffer another thread's take hid from it stays for the next stream, or for [end]. */
        fun trim() {
            val now = made.load()
            if (now is Made.Yes) now.pool.trim()
        }

        fun end() {
            val now = made.load()
            if (now is Made.Yes) now.pool.keepNothing()
        }

        fun kept(): Int {
            val now = made.load()
            return if (now is Made.Yes) now.pool.stats().currentPoolSize else 0
        }
    }

    companion object {
        /** The most idle buffers a connection keeps: joins of frames that span reads, one at a time per stream reading. */
        const val MAX_KEPT = 4
        private val STAGING_BYTES = 4.KiB
    }
}
