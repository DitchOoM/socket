package com.ditchoom.testshared

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The buffers a test's fixtures have taken and not given back, remembered so the test gives them back. wasm's linear memory is
 * not garbage collected and never shrinks, and every test of a module shares one pool of it, so a fixture that allocates and
 * lets go leaves memory no later test gets (`WasmLinearMemoryGuard` fails a class that does). [BufferFactory.Default] is the
 * factory the library hands out; this one is the same, plus a list of what is still out: a buffer freed (by the code under test,
 * or by `freeIfNeeded`) leaves the list, so on a platform whose garbage collector reclaims buffers the list holds only what
 * the test never freed.
 *
 * Call [releaseAll] when the test is over, from an `@AfterTest`: nothing the test started may still be touching its buffers.
 * A buffer resting in a pool made over this factory is out too, and goes back with the rest.
 *
 * Buffers are allocated and freed from whatever thread the code under test runs on (connection loops, dispatcher workers), while
 * the test thread calls [releaseAll], so the record is lock-free: a push-only stack drained by one atomic exchange. A buffer
 * freed early stays on the stack as a freed entry (its memory is already given back) and is dropped at the next [releaseAll];
 * one allocated while a [releaseAll] is draining lands on the stack for the next one, never lost.
 */
@OptIn(InternalBufferApi::class, ExperimentalAtomicApi::class)
internal open class TrackedBufferFactory(
    private val source: BufferFactory,
) : BufferFactory {
    private class Node(
        val buffer: Tracked,
        val next: Node?,
    )

    private val out = AtomicReference<Node?>(null)

    override val allocatesNativeMemory: Boolean get() = source.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val buffer = Tracked(source.allocate(size, byteOrder))
        while (true) {
            val head = out.load()
            if (out.compareAndSet(head, Node(buffer, head))) return buffer
        }
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = source.wrap(array, byteOrder)

    /** Every buffer still out, given back. */
    fun releaseAll() {
        var node = out.exchange(null)
        while (node != null) {
            node.buffer.freeNativeMemory()
            node = node.next
        }
    }

    private class Tracked(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freed = AtomicBoolean(false)

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freed.load()

        override fun freeNativeMemory() {
            if (!freed.compareAndSet(expectedValue = false, newValue = true)) return
            inner.freeNativeMemory()
        }
    }
}

/** The process-wide record the fixtures share. */
internal object FixtureBuffers : TrackedBufferFactory(BufferFactory.Default)
