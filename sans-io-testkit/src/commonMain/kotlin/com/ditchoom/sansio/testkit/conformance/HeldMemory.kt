@file:OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)

package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [BufferFactory] that knows how much of it is out: the capacity of every buffer it made and did not get back, [now] and at its [peak].
 * Any thread. For whatever says it holds at most so much, see [assertBoundIsHeld].
 */
public class HeldMemory(
    private val delegate: BufferFactory = BufferFactory.Default,
) : BufferFactory {
    private val out = AtomicLong(0)
    private val most = AtomicLong(0)

    public val now: ByteCount get() = out.load().bytes
    public val peak: ByteCount get() = most.load().bytes

    override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val buffer = delegate.allocate(size, byteOrder)
        val held = out.addAndFetch(buffer.capacity.toLong())
        while (true) {
            val before = most.load()
            if (held <= before || most.compareAndSet(before, held)) return Held(buffer)
        }
    }

    @Suppress("NoByteArrayInProd") // BufferFactory.wrap's own signature: the caller's array, wrapped and not counted
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = delegate.wrap(array, byteOrder)

    private inner class Held(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val held = inner.capacity.toLong()
        private val freed = AtomicBoolean(false)

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freed.load()

        override fun freeNativeMemory() {
            if (!freed.compareAndSet(expectedValue = false, newValue = true)) return
            out.addAndFetch(-held)
            inner.freeNativeMemory()
        }
    }
}

/**
 * The row that every recorder, queue, inbox and ring with a bound runs: **the bound counts what is really held.** What [fill] holds of
 * [memory] at any moment is at most [bound], as its documentation says it, and [beside], what that says comes on top. [fill] offers far more
 * than fits, in pieces much smaller than a buffer: a bound that counts the bytes it was asked for passes with large ones. A holder that
 * never comes near its bound shows nothing, so [fill] has to reach [least] of it, half unless the bound counts something else too.
 */
public inline fun assertBoundIsHeld(
    name: String,
    memory: HeldMemory,
    bound: ByteCount,
    beside: ByteCount = 0.bytes,
    least: ByteCount = (bound.inWholeBytes / 2).bytes,
    fill: () -> Unit,
) {
    fill()
    val peak = memory.peak.inWholeBytes
    val most = bound.inWholeBytes + beside.inWholeBytes
    if (peak > most) throw AssertionError("$name held $peak B; its bound is $bound and $beside beside it")
    if (peak < least.inWholeBytes) throw AssertionError("$name held $peak B at most: too little was offered to test a bound of $bound")
}
