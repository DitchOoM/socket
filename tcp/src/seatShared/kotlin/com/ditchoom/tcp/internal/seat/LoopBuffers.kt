@file:OptIn(RawPoolApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode

/**
 * Buffers taken and given back on one thread (a loop's): a single-threaded raw pool, so a take and a give-back cost no
 * atomic and allocate nothing once warm. Every buffer out is listed in [lent], and a give-back that is not on the owner
 * thread, or of a buffer not listed (a second give-back, or another pool's), throws [LoopBufferMisuse] before the pool
 * sees it: the pool never holds a buffer twice, in release builds too.
 */
internal class LoopBuffers(
    private val owner: ThreadMark,
    private val factory: BufferFactory,
    chunk: Int,
    maxOut: Int = DEFAULT_MAX_OUT,
) {
    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, defaultBufferSize = chunk.bytes, factory = factory)

    /** The buffers out, packed at the front; [out] of them. */
    private val lent = arrayOfNulls<PlatformBuffer>(maxOut)
    private var out = 0

    /** Buffers out now. */
    val outstanding: Int get() = out

    /** Owner thread: a write-ready buffer of at least [minSize] bytes. Throws [LoopBufferMisuse.TooManyOut] past [maxOut]. */
    fun take(minSize: Int = 0): PlatformBuffer {
        onOwner()
        if (out == lent.size) throw LoopBufferMisuse.TooManyOut(lent.size)
        val buffer = pool.acquireRaw(minSize.bytes)
        lent[out++] = buffer
        return buffer
    }

    /** Owner thread: gives back [buffer], taken here and not given back since. The caller must not touch it after. */
    fun giveBack(buffer: PlatformBuffer) {
        onOwner()
        val at = indexOf(buffer)
        if (at < 0) throw LoopBufferMisuse.NotLent()
        // Packed: the last one out fills the hole.
        lent[at] = lent[--out]
        lent[out] = null
        pool.releaseRaw(buffer)
    }

    /** Owner thread: frees what the pool caches. Buffers still out stay out (their holders give them back). */
    fun clear() {
        onOwner()
        // A factory that is itself a pool IS this pool (a pool never nests): the process's memory is not this loop's to trim.
        if (pool !== factory) pool.trim()
    }

    private fun indexOf(buffer: PlatformBuffer): Int {
        for (i in 0 until out) if (lent[i] === buffer) return i
        return -1
    }

    private fun onOwner() {
        if (!owner.isCurrent) throw LoopBufferMisuse.WrongThread(owner.name)
    }

    companion object {
        /** Buffers out at once: a loop consumes what it takes before its next turn, so a handful is plenty. */
        const val DEFAULT_MAX_OUT = 16
    }
}

/** A [LoopBuffers] call that broke its contract; nothing changed. */
internal sealed class LoopBufferMisuse(
    message: String,
) : IllegalStateException(message) {
    /** Called off the thread that owns the buffers. */
    class WrongThread(
        owner: String,
    ) : LoopBufferMisuse("loop buffers are taken and given back on their loop's thread ($owner) only")

    /** The buffer is not out: given back twice, or taken from another pool. */
    class NotLent : LoopBufferMisuse("buffer given back that is not out: a second give-back, or another pool's buffer")

    /** More buffers out than the loop keeps track of: a holder is not giving them back. */
    class TooManyOut(
        max: Int,
    ) : LoopBufferMisuse("more than $max loop buffers out: one is not being given back")
}
