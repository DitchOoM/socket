package com.ditchoom.testshared

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer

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
 */
@OptIn(InternalBufferApi::class)
internal object FixtureBuffers : BufferFactory {
    private val out = HashSet<Tracked>()

    override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Tracked(BufferFactory.Default.allocate(size, byteOrder)).also { out.add(it) }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)

    /** Every buffer still out, given back. */
    fun releaseAll() {
        for (buffer in out.toList()) buffer.freeNativeMemory()
        out.clear()
    }

    private class Tracked(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private var freed = false

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freed

        override fun freeNativeMemory() {
            if (freed) return
            freed = true
            out.remove(this)
            inner.freeNativeMemory()
        }
    }
}
