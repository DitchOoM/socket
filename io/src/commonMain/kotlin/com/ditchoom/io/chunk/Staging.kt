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
class Staging(
    private val memory: BufferFactory,
) {
    /** The pool staging made over a plain factory is its own: a pool it was given belongs to whoever gave it. */
    private val own: BufferPool? =
        if (memory is BufferPool || memory is PoolBackedMemory) {
            null
        } else {
            BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = STAGING_BYTES, factory = memory)
        }

    private val pool: BufferPool = own ?: memory as? BufferPool ?: (memory as PoolBackedMemory).pool

    /** Whether staging still keeps buffers for reuse: after [close] it keeps none of its own pool's. */
    private enum class Life { Open, Closed }

    private val life = AtomicReference(Life.Open)

    /** A write-ready buffer of at least [size] bytes; back with [giveBack], once. */
    fun take(size: Int): PlatformBuffer = pool.acquireRaw(size.bytes)

    fun giveBack(buffer: PlatformBuffer) {
        pool.releaseRaw(buffer)
        if (own != null && life.load() === Life.Closed) own.trim()
    }

    /**
     * The link ended: what its own pool keeps idle goes back to the factory, and a buffer still out is freed when it is given
     * back. Nothing for a pool staging was given. Safe to call again.
     */
    fun close() {
        life.store(Life.Closed)
        own?.trim()
    }

    /**
     * A chain over this memory to build one write in ([com.ditchoom.io.write] with a builder); sealed, its runs leave as they are.
     * After [close] the chain is over a pool that keeps no run (a chain's runs go back to its pool, not through [giveBack]), so
     * a write built on a link that has ended frees its memory to the factory when the write is over.
     */
    fun chain(): ChainedWriteBuffer =
        if (own != null && life.load() === Life.Closed) {
            ChainedWriteBuffer(
                BufferPool(
                    threadingMode = ThreadingMode.MultiThreaded,
                    maxPoolSize = 0,
                    defaultBufferSize = STAGING_BYTES,
                    factory = memory,
                ),
            )
        } else {
            ChainedWriteBuffer(pool)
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

    private companion object {
        const val LARGEST = 1 shl 30
        val STAGING_BYTES = 4.KiB
    }
}
