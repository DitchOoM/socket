@file:OptIn(RawPoolApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A factory whose buffers are runs of [pool]: staging takes and gives back through that pool itself, because a pool made over
 * the factory would be handed runs of another pool and refuse to take them back.
 */
@InternalIoApi
interface PoolBackedMemory {
    val pool: BufferPool
}

/**
 * Buffers that never leave the library, shared by every link that was given the same [memory]: a value is encoded into
 * one to be sent, and a frame that spans reads is put together in one. Taken and given back on any thread. When [memory]
 * is a [BufferPool] the buffers go through its raw take and give-back (no wrapper, no allocation once warm); any other
 * factory is put behind a pool of its own memory (as `ReadBufferSource` does for reads), so a plain factory costs no
 * allocation per send either: staging over it allocated 336 B per encoded-value send (`ScopedIoAllocationTest`).
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
class Staging private constructor(
    private val memory: BufferFactory,
    start: Life,
) {
    /** Staging over [memory], open: a link that is running. */
    constructor(memory: BufferFactory) : this(memory, Life.opened(memory))

    /**
     * Where staging's buffers come from and whether it still keeps them. A pool staging was given is [Lent] and belongs to
     * whoever gave it; one made over a plain factory is staging's own, [OwnOpen] until the link ends and [OwnClosed] after.
     */
    private sealed interface Life {
        val pool: BufferPool

        class Lent(
            override val pool: BufferPool,
        ) : Life

        /** A pool [memory] names when staging first takes from it, not when staging is made: a connection's pool is not made for streams that never join. */
        class Backed(
            private val memory: PoolBackedMemory,
        ) : Life {
            override val pool: BufferPool get() = memory.pool
        }

        class OwnOpen(
            override val pool: BufferPool,
        ) : Life

        class OwnClosed(
            override val pool: BufferPool,
        ) : Life

        companion object {
            fun opened(memory: BufferFactory): Life =
                when (memory) {
                    is BufferPool -> Lent(memory)
                    is PoolBackedMemory -> Backed(memory)
                    else -> OwnOpen(ownPoolOver(memory))
                }

            fun ended(memory: BufferFactory): Life =
                when (memory) {
                    is BufferPool -> Lent(memory)
                    is PoolBackedMemory -> Backed(memory)
                    else -> OwnClosed(ownPoolOver(memory))
                }

            private fun ownPoolOver(memory: BufferFactory): BufferPool =
                BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = STAGING_BYTES, factory = memory)
        }
    }

    private val life = AtomicReference(start)

    /** A write-ready buffer of at least [size] bytes; back with [giveBack], once. */
    fun take(size: Int): PlatformBuffer = life.load().pool.acquireRaw(size.bytes)

    /** Gives [buffer] back to the pool it was taken from; a link that has ended keeps nothing of it. */
    fun giveBack(buffer: PlatformBuffer) {
        life.load().pool.releaseRaw(buffer)
        settled()
    }

    /**
     * A write that built on [chain] is over (its runs went back to the pool): when the link ended while it ran, what the run
     * left idle goes to the factory. The one place a returned run meets the link's state.
     */
    fun settled() {
        val now = life.load()
        if (now is Life.OwnClosed) now.pool.keepNothing()
    }

    /**
     * The link ended: what its own pool keeps idle goes back to the factory, and a buffer still out is freed when it is given
     * back ([giveBack], [settled]). Nothing for a pool staging was given. Safe to call again.
     */
    fun close() {
        while (true) {
            val now = life.load()
            if (now !is Life.OwnOpen || life.compareAndSet(now, Life.OwnClosed(now.pool))) break
        }
        settled()
    }

    /**
     * A chain over this memory to build one write in ([com.ditchoom.io.write] with a builder); sealed, its runs leave as they are.
     * Its runs go back to the pool, not through [giveBack]: the write ends with [settled]. A chain made after the link ended
     * is over a pool that keeps no run, so its memory goes to the factory when the write is over.
     */
    fun chain(): ChainedWriteBuffer =
        when (val now = life.load()) {
            is Life.OwnClosed ->
                ChainedWriteBuffer(
                    BufferPool(
                        threadingMode = ThreadingMode.MultiThreaded,
                        maxPoolSize = 0,
                        defaultBufferSize = STAGING_BYTES,
                        factory = memory,
                    ),
                )
            else -> ChainedWriteBuffer(now.pool)
        }

    /** [value] encoded, ready to read; what [encoder] throws is thrown unchanged. */
    fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): PlatformBuffer {
        var size =
            encoder.wireSize(value, EncodeContext.Empty).likely.toIntClamped()
        while (true) {
            val buffer = take(size)
            val writer = GapZeroingWriter.over(buffer)
            try {
                // The pool's memory holds another value's bytes: the writer zeroes any gap the encoder leaves.
                encoder.encode(writer, value, EncodeContext.Empty)
            } catch (overflow: BufferOverflowException) {
                val had = buffer.capacity
                giveBack(buffer)
                if (had > LARGEST / 2) throw overflow
                size = had * 2
                continue
            } catch (thrown: Throwable) {
                giveBack(buffer)
                throw thrown
            } finally {
                GapZeroingWriter.release(writer)
            }
            buffer.resetForRead()
            return buffer
        }
    }

    companion object {
        private const val LARGEST = 1 shl 30
        private val STAGING_BYTES = 4.KiB

        /** Staging over [memory] for a link that has already ended: it keeps nothing of its own. */
        fun ended(memory: BufferFactory): Staging = Staging(memory, Life.ended(memory))
    }
}
