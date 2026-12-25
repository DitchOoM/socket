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
 * freed early empties its entry (a platform whose garbage collector reclaims buffers must not find them kept reachable) and the
 * empty entry is dropped at the next [releaseAll]; one allocated while a [releaseAll] is draining lands on the stack for the next one, never lost.
 */
@OptIn(InternalBufferApi::class, ExperimentalAtomicApi::class)
internal open class TrackedBufferFactory(
    private val source: BufferFactory,
) : BufferFactory {
    /** A stack entry; its [slot] is emptied when the buffer is freed, so a freed buffer is not kept reachable by the record. */
    private class Node(
        val slot: AtomicReference<Tracked?>,
        val next: Node?,
    )

    private val out = AtomicReference<Node?>(null)

    override val allocatesNativeMemory: Boolean get() = source.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val slot = AtomicReference<Tracked?>(null)
        val buffer = Tracked(source.allocate(size, byteOrder), slot)
        slot.store(buffer)
        while (true) {
            val head = out.load()
            if (out.compareAndSet(head, Node(slot, head))) return buffer
        }
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = source.wrap(array, byteOrder)

    /** How many buffers were taken and not given back. */
    fun stillOut(): Int {
        var count = 0
        var node = out.load()
        while (node != null) {
            if (node.slot.load() != null) count++
            node = node.next
        }
        return count
    }

    /** Every buffer still out, given back. */
    fun releaseAll() {
        var node = out.exchange(null)
        while (node != null) {
            node.slot.exchange(null)?.freeNativeMemory()
            node = node.next
        }
    }

    private class Tracked(
        private val inner: PlatformBuffer,
        private val slot: AtomicReference<Tracked?>,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val freed = AtomicBoolean(false)

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freed.load()

        override fun freeNativeMemory() {
            if (!freed.compareAndSet(expectedValue = false, newValue = true)) return
            slot.store(null)
            inner.freeNativeMemory()
        }
    }
}

/** The process-wide record the fixtures share. */
internal object FixtureBuffers : TrackedBufferFactory(BufferFactory.Default)
