@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration.Companion.seconds

/** A factory that counts what it made and what was freed, so a test says how many buffers a stream's ending left out. */
internal class CountedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory {
    private val made = AtomicInt(0)
    private val freed = AtomicInt(0)
    private val freedAgain = AtomicInt(0)

    /** Buffers made and not freed. */
    val outstanding: Int get() = made.load() - freed.load()
    val doubleFrees: Int get() = freedAgain.load()

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made.fetchAndIncrement()
        return Counted(inner.allocate(size, byteOrder))
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    private inner class Counted(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        private val gone = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = buffer

        override fun freeNativeMemory() {
            if (gone.fetchAndIncrement() > 0) {
                freedAgain.fetchAndIncrement()
                return
            }
            freed.fetchAndIncrement()
            buffer.freeNativeMemory()
        }
    }
}

/** What the library is given as its memory in a measurement: a plain factory, or a real pool over the counting one. */
internal enum class MemoryKind { Plain, Pool }

/** The memory under test: [given] is what a transport is configured with; [counted] sees every buffer made under it. */
internal class MemoryUnderTest(
    val kind: MemoryKind,
) {
    val counted = CountedMemory()
    val pool: BufferPool? =
        if (kind ==
            MemoryKind.Pool
        ) {
            BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB, factory = counted)
        } else {
            null
        }
    val given: BufferFactory = pool ?: counted

    /** Buffers of the pool handed out and not given back (a pool keeps the idle ones on purpose), or the factory's outstanding for a plain one. */
    fun held(): Long = pool?.stats()?.let { it.poolMisses - it.currentPoolSize } ?: counted.outstanding.toLong()

    /** What the factory made and has not got back, less what lies idle in the pool: for a whole connection, whose odd sizes a pool frees and does not keep. */
    private fun out(): Long = counted.outstanding.toLong() - (pool?.stats()?.currentPoolSize?.toLong() ?: 0L)

    /** As [awaitHeld], for [out]. */
    suspend fun awaitOut(atMost: Long): Long = settledAt(atMost) { out() }

    /** Suspends until at most [atMost] are held: the give-back is the event, as other threads end the stream (no clock; a leak hangs until the test's own timeout). */
    suspend fun awaitHeld(atMost: Long): Long = settledAt(atMost) { held() }

    /** The reading of [level] that ended the wait, not one more: a thread still at work may borrow a buffer again right after. */
    private suspend inline fun settledAt(
        atMost: Long,
        crossinline level: () -> Long,
    ): Long {
        var read = level()
        // The bound only turns a leak into a failure message instead of the test's own timeout; it is not what the wait waits for.
        kotlinx.coroutines.withTimeoutOrNull(20.seconds) {
            while (read > atMost) {
                kotlinx.coroutines.yield()
                read = level()
            }
        }
        return read
    }
}
