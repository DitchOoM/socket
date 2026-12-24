@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.BufferPool
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch

/** The budget the memory of a recorder's pieces is counted in. Any thread. */
internal interface PieceBudget {
    /** Takes [bytes] when they fit. */
    fun charge(bytes: Long): Boolean

    /** Gives [bytes] back; takes them, fit or not, when negative. */
    fun refund(bytes: Long)

    /** For pieces something else bounds. */
    object Unbounded : PieceBudget {
        override fun charge(bytes: Long): Boolean = true

        override fun refund(bytes: Long) = Unit
    }
}

/**
 * Where the pieces a recorder keeps lie, made in [memory]. A pool's smallest cell is far larger than a header or a frame of a few bytes, so
 * small pieces lie one after the other in cells of [SHARED] bytes; a larger one has a cell of its own, and every one has when [memory] is not
 * a pool. A shared cell goes back when the last piece in it does.
 *
 * What a shared cell keeps is in [budget] whole for as long as it is kept: a piece in it is counted by its fact, the rest of the cell by the
 * cell. Any thread, no lock.
 */
internal class KeptPieces(
    val memory: BufferFactory,
    private val budget: PieceBudget,
) {
    private sealed interface Open {
        object None : Open

        /** The recorder gave everything back: a piece made now is given back by whoever finds the recorder over. */
        object Shut : Open

        class On(
            val cell: SharedCell,
        ) : Open
    }

    private val open = AtomicReference<Open>(Open.None)

    /** A buffer for [size] bytes, freed like any other. */
    fun room(size: Int): PlatformBuffer {
        if (size == 0 || size > SMALL || memory !is BufferPool) return memory.room(size)
        while (true) {
            val now = open.load()
            when (now) {
                Open.Shut -> return memory.room(size)
                is Open.On -> {
                    val at = now.cell.take(size)
                    if (at >= 0) return KeptPiece(now.cell, now.cell.buffer.slice(at, size, ByteOrder.BIG_ENDIAN), size)
                }
                Open.None -> Unit
            }
            if (!budget.charge(SHARED.toLong())) return memory.room(size)
            val next = SharedCell(memory.room(SHARED), budget)
            if (open.compareAndSet(now, Open.On(next))) {
                if (now is Open.On) now.cell.letGo()
            } else {
                next.letGo()
            }
        }
    }

    /** No piece is added to a shared cell any more: the last one goes back with its pieces. */
    fun shut() {
        val was = open.exchange(Open.Shut)
        if (was is Open.On) was.cell.letGo()
    }

    companion object {
        const val SHARED = 4096

        /** The largest piece that shares a cell: at most this much of one is left empty when it is full. */
        const val SMALL = SHARED / 8
    }
}

/** A cell that pieces share, held by each of them and by whoever still adds to it. Its whole size was charged to [budget]. */
internal class SharedCell(
    val buffer: PlatformBuffer,
    private val budget: PieceBudget,
) {
    private val holders = AtomicInt(1)
    private val tail = AtomicInt(0)

    /** Where a piece of [size] bytes lies, held for it; -1 when there is no room, or nobody holds the cell. */
    fun take(size: Int): Int {
        while (true) {
            val now = holders.load()
            if (now == 0) return FULL
            if (holders.compareAndSet(now, now + 1)) break
        }
        while (true) {
            val at = tail.load()
            if (at + size > KeptPieces.SHARED) {
                letGo()
                return FULL
            }
            if (tail.compareAndSet(at, at + size)) {
                // Its fact counts it from here on.
                budget.refund(size.toLong())
                return at
            }
        }
    }

    /** A piece of [size] bytes went back, and its fact counts it no more; the cell does while it is held. */
    fun returned(size: Int) {
        budget.refund(-size.toLong())
        letGo()
    }

    fun letGo() {
        if (holders.decrementAndFetch() != 0) return
        buffer.freeNativeMemory()
        budget.refund(KeptPieces.SHARED.toLong())
    }

    private companion object {
        const val FULL = -1
    }
}

/** [size] bytes of [cell]. */
private class KeptPiece(
    private val cell: SharedCell,
    private val view: PlatformBuffer,
    private val size: Int,
) : PlatformBuffer by view,
    BufferWrapper {
    private val freed = AtomicBoolean(false)

    override fun wrapped(): PlatformBuffer = view

    override fun freeNativeMemory() {
        if (!freed.compareAndSet(expectedValue = false, newValue = true)) return
        view.freeNativeMemory()
        cell.returned(size)
    }
}
