package com.ditchoom.http.h3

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
 * A [BufferFactory] that counts what it allocates and what is freed, and remembers where each allocation came from, so a
 * test can say which buffers a connection never gave back. Every platform runs it; wasm's linear memory and a native
 * pool free nothing on their own.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class TrackingBuffers(
    private val delegate: BufferFactory = BufferFactory.Default,
) : BufferFactory {
    private val entries = ArrayDeque<Entry>()

    override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

    class Entry(
        val size: Int,
        val site: Throwable,
    ) {
        /** The buffer this entry counts while it is out, so [releaseAll] can give back what a test left out; a freed buffer is not kept. */
        var buffer: PlatformBuffer? = null

        private val freedFlag = AtomicInt(0)
        val freed: Boolean get() = freedFlag.load() != 0

        fun free(): Boolean =
            freedFlag.compareAndSet(0, 1).also { first ->
                if (first) buffer = null
            }
    }

    val allocations: Int get() = entries.size

    private val twice = AtomicInt(0)

    /** Buffers freed more than once: a pooled buffer given back twice is handed to two owners. */
    val freedTwice: Int get() = twice.load()
    val live: List<Entry> get() = entries.filter { !it.freed }

    /** The allocations of exactly [size] bytes: a test that sizes its pieces uniquely counts what a piece cost. */
    fun allocationsOfSize(size: Int): List<Entry> = entries.filter { it.size == size }

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val entry = Entry(size.toIntClamped(), Throwable("allocated $size.toIntClamped()"))
        entries.addLast(entry)
        return Tracked(delegate.allocate(size, byteOrder), entry, twice).also { entry.buffer = it }
    }

    /**
     * Gives back every buffer still out, so a test that ends with some in hand (a session cut off mid-read, a pool's room)
     * leaves no linear memory behind: wasm's is not garbage collected, and one pool of 256 MB is shared by every test.
     */
    fun releaseAll() {
        for (entry in entries) if (!entry.freed) entry.buffer?.freeNativeMemory()
        entries.clear()
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = delegate.wrap(array, byteOrder)

    /** The live buffers by size, with the first frames of one allocation site each, for a failure message. */
    fun describeLive(): String =
        live.groupBy { it.size }.entries.joinToString("\n") { (size, group) ->
            "  ${group.size} x $size B, first at:\n" +
                group
                    .first()
                    .site
                    .stackTraceToString()
                    .lines()
                    .drop(1)
                    .take(14)
                    .joinToString("\n") { "      $it" }
        }

    @OptIn(InternalBufferApi::class)
    private class Tracked(
        private val inner: PlatformBuffer,
        private val entry: Entry,
        private val twice: AtomicInt,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = entry.freed

        override fun freeNativeMemory() {
            if (entry.free()) inner.freeNativeMemory() else twice.addAndFetch(1)
        }
    }
}
