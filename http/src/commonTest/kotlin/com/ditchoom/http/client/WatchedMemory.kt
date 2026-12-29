package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** Memory that says what was read of it after it was given back, how often it was, and runs [atRead] before the next octet read. */
@OptIn(ExperimentalAtomicApi::class)
internal class WatchedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory {
    val made = ArrayList<Watched>()
    val readsAfterFree = AtomicInt(0)
    var atRead: () -> Unit = {}

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Watched(inner.allocate(size, byteOrder)).also { made += it }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    inner class Watched(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        val frees = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = buffer

        override fun get(index: Int): Byte {
            atRead.also { atRead = {} }()
            if (frees.load() != 0) readsAfterFree.incrementAndFetch().let { }
            return buffer.get(index)
        }

        override fun freeNativeMemory() {
            frees.incrementAndFetch().let { }
            buffer.freeNativeMemory()
        }
    }
}
