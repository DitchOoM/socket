@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [BufferFactory] that counts the buffers it made and nobody freed: the leak check of a test that must give back everything
 * it took (a recording read from a file, a replay, a saved file). Give it where the code under test takes its memory, and
 * [assertNoneLive] at the end.
 *
 * ```
 * val memory = LiveBuffers()
 * replayTest(file, player, memory) { played -> ... }
 * memory.assertNoneLive()
 * ```
 */
@OptIn(ExperimentalAtomicApi::class)
public class LiveBuffers(
    private val delegate: BufferFactory = BufferFactory.managed(),
) : BufferFactory {
    private val made = AtomicInt(0)
    private val freed = AtomicInt(0)

    override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

    /** How many buffers were made. */
    public val allocations: Int get() = made.load()

    /** How many buffers were made and not freed. */
    public val live: Int get() = made.load() - freed.load()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made.addAndFetch(1)
        return Counted(delegate.allocate(size, byteOrder), freed)
    }

    @Suppress("NoByteArrayInProd") // BufferFactory.wrap's own signature: the caller's array, wrapped and not counted
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = delegate.wrap(array, byteOrder)

    /** Fails with how many buffers are still held, unless there are none. */
    public fun assertNoneLive() {
        if (live != 0) throw AssertionError("$live of $allocations buffers were never given back")
    }

    private class Counted(
        private val inner: PlatformBuffer,
        private val freedCount: AtomicInt,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freedFlag = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freedFlag.load() != 0

        override fun freeNativeMemory() {
            if (!freedFlag.compareAndSet(0, 1)) return
            freedCount.addAndFetch(1)
            inner.freeNativeMemory()
        }
    }
}
