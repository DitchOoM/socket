package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch

/**
 * A buffer larger than what was asked for ([whole], of a pool of 64 KiB runs), given out in parts one behind the other. Only the parts hold it:
 * the last of them freed gives it back, and nothing more is cut from it then. Made with its first part, [first] bytes at 0, which is taken with [part].
 * Any thread.
 */
@OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)
internal class SharedRun(
    private val whole: PlatformBuffer,
    first: Int,
) {
    private val holders = AtomicInt(1)
    private val tail = AtomicInt(first)

    /** Where the next [size] bytes begin, held for their [part]; [NONE] when so many are not left, or the buffer went back. */
    fun next(size: Int): Int {
        while (true) {
            val now = holders.load()
            if (now == 0) return NONE
            if (holders.compareAndSet(now, now + 1)) break
        }
        while (true) {
            val at = tail.load()
            if (size > whole.capacity - at) {
                letGo()
                return NONE
            }
            if (tail.compareAndSet(at, at + size)) return at
        }
    }

    /** The [size] bytes at [at], which [next] answered or which are the first: once each. */
    fun part(
        at: Int,
        size: Int,
    ): PlatformBuffer = Part(this, at, size)

    private fun letGo() {
        if (holders.decrementAndFetch() == 0) whole.freeNativeMemory()
    }

    /** The [size] bytes of [run] that begin at [at]. */
    private class Part(
        private val run: SharedRun,
        at: Int,
        size: Int,
        private val view: PlatformBuffer = run.whole.slice(at, size, run.whole.byteOrder),
    ) : PlatformBuffer by view,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = view

        // The view holds a share of a pooled run of its own: both go back, or the run never does.
        override fun freeNativeMemory() {
            try {
                view.freeNativeMemory()
            } finally {
                run.letGo()
            }
        }
    }

    companion object {
        const val NONE = -1
    }
}
