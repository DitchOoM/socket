@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.acquireKept
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsPinnedShare

/**
 * A buffer of this memory for [size] bytes that a recording keeps. A pool lends whole cells, made for reads that go back at once: a
 * piece that stays gets the smallest cell that holds it, at most four times its size above 256 B.
 */
internal fun BufferFactory.room(size: Int): PlatformBuffer {
    if (this !is BufferPool || size == 0) return allocate(size.bytes)
    val cell = acquireKept(this, size)
    if (cell is PlatformBuffer && cell.byteOrder == ByteOrder.BIG_ENDIAN) return cell
    cell.freeIfNeeded()
    return allocate(size.bytes)
}

/** The memory [this] alone keeps from its factory: the whole cells, not only the bytes in them. */
internal fun ByteSegments.pinned(): Long = if (handleOf(this) == 0L) 0L else segmentsPinnedShare(handleOf(this)).toLong()

/** What a [Recorder] counts for the bytes its facts hold. */
internal sealed interface Counts {
    fun of(fact: HoldsBytes): Long

    /** The memory they keep from the factory: what the budget of a running recording bounds. */
    object Memory : Counts {
        override fun of(fact: HoldsBytes): Long =
            when (fact) {
                is Arrived -> fact.pinned
                is BytesSent -> fact.pinned
                is LayerEvent -> fact.call.pinned
                is RandomUsed -> fact.pinned
                is Submitted -> fact.call.pinned
                is UploadEnded -> fact.kept.pinned
                is UploadSent -> fact.pinned
                else -> fact.held.inWholeBytes
            }
    }

    /** The bytes themselves: a recording read back or edited is checked against what its file says, whatever memory it is read into. */
    object Content : Counts {
        override fun of(fact: HoldsBytes): Long = fact.held.inWholeBytes
    }
}
