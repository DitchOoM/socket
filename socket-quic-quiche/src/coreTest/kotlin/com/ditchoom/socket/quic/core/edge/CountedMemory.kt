@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.quic.network
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicIntArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** A pool of one connection side's own: every buffer it made is free in it, or [out] with the side. */
internal class CountedPool {
    val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 512, defaultBufferSize = 2048, factory = BufferFactory.deterministic())

    fun out(): Int = pool.stats().let { (it.poolMisses - it.currentPoolSize).toInt() }
}

/**
 * The memory of a model: three buffers, each out or free. It counts the give-backs of a buffer that was not out, and
 * [touched] the use of one that is not. [onGiveBack] runs as a buffer goes back, before it is free.
 */
internal class ModelMemory : StreamMemory {
    private val out = AtomicIntArray(BUFFERS.size)
    private val doubles = AtomicInt(0)
    private val late = AtomicInt(0)
    var onGiveBack: () -> Unit = {}

    override fun take(size: Int): PlatformBuffer {
        for (at in BUFFERS.indices) if (out.compareAndSetAt(at, 0, 1)) return BUFFERS[at]
        throw AssertionError("the model's streams hold more buffers than they can")
    }

    override fun watch(holder: MemoryHolder) = Unit

    override fun giveBack(
        buffer: PlatformBuffer,
        used: Int,
    ) {
        onGiveBack()
        if (!out.compareAndSetAt(indexOf(buffer), 1, 0)) doubles.incrementAndFetch()
    }

    /** Somebody reads or writes [buffer] now. */
    fun touched(buffer: Any) {
        if (out.loadAt(indexOf(buffer)) == 0) late.incrementAndFetch()
    }

    fun gaveBackTwice(): Int = doubles.load()

    fun touchedLate(): Int = late.load()

    fun out(): Int {
        var count = 0
        for (at in BUFFERS.indices) count += out.loadAt(at)
        return count
    }

    private fun indexOf(buffer: Any): Int {
        for (at in BUFFERS.indices) if (BUFFERS[at] === buffer) return at
        throw AssertionError("not the model's buffer")
    }

    private companion object {
        val BUFFERS = List(3) { BufferFactory.network().allocate(LentBytes.ROOM) }
    }
}
