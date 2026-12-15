package com.ditchoom.sansio.testkit.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [BufferFactory] that reports the capacity of every buffer it makes, and of every one freed, to the run in progress
 * ([Work.heldPeak], [Work.heldAtEnd]). A table gives its machine's pool this factory and sets a [ConformanceTable.heldBudget]:
 * the byte-by-byte split then fails a machine that holds a buffer for each piece it is sent, however right its verdict.
 *
 * Capacity is what counts, so a pool that keeps a buffer it is given back reads as holding it: use `maxPoolSize = 0`, and a
 * buffer is held exactly while the machine has it.
 *
 * ```
 * // one pooled 64 KiB buffer, and the message held at most twice over
 * override val heldBudget get() = HeldBudget(base = 64L * 1024, perByte = 2)
 *
 * override fun observe(case: Case<Verdict>, steps: List<Step>): Verdict {
 *     val pool = BufferPool(ThreadingMode.SingleThreaded, maxPoolSize = 0, factory = HeldBuffers())
 *     val parser = Parser(pool)
 *     for (step in steps) if (step is Step.Peer) parser.feed(step.bytes)
 *     return parser.close().also { /* every buffer the parser took is given back here */ }
 * }
 * ```
 */
@OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)
public class HeldBuffers(
    private val delegate: BufferFactory = BufferFactory.Default,
) : BufferFactory {
    override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val buffer = delegate.allocate(size, byteOrder)
        WorkMeter.heldChanged(buffer.capacity.toLong())
        return Held(buffer)
    }

    @Suppress("NoByteArrayInProd") // BufferFactory.wrap's own signature: the caller's array, wrapped and not counted
    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = delegate.wrap(array, byteOrder)

    private class Held(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val held = inner.capacity.toLong()
        private val freedFlag = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freedFlag.load() != 0

        override fun freeNativeMemory() {
            if (!freedFlag.compareAndSet(0, 1)) return
            WorkMeter.heldChanged(-held)
            inner.freeNativeMemory()
        }
    }
}
