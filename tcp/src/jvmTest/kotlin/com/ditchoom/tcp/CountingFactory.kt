@file:OptIn(InternalBufferApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import java.util.concurrent.atomic.AtomicInteger

/**
 * A factory that frees by hand, like a user's: every buffer it made must be given back with `freeNativeMemory`, exactly once.
 * What it counts is what a connection built on it took and did not return.
 */
internal class CountingFactory(
    private val real: BufferFactory = BufferFactory.deterministic(),
) : BufferFactory {
    private val made = AtomicInteger()
    private val freed = AtomicInteger()
    private val freedTwice = AtomicInteger()

    /** Buffers made and not given back yet. */
    val outstanding: Int get() = made.get() - freed.get()

    /** Buffers freed more than once: a second free of one buffer. */
    val doubleFrees: Int get() = freedTwice.get()

    override val allocatesNativeMemory: Boolean get() = real.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made.incrementAndGet()
        return Counted(real.allocate(size, byteOrder))
    }

    @Suppress("NoByteArrayInProd") // BufferFactory.wrap's own signature
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = real.wrap(array, byteOrder)

    private inner class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        private val gone = AtomicInteger()

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            if (gone.getAndIncrement() > 0) {
                freedTwice.incrementAndGet()
                return
            }
            freed.incrementAndGet()
            inner.freeNativeMemory()
        }
    }
}
