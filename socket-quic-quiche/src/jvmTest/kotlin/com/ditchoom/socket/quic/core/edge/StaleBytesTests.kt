@file:OptIn(RawPoolApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pool memory moves between connections unzeroed. What a reader may see of it (a lent view whose limit its holder
 * raises past the bytes lent) is zeros where this connection wrote nothing, whatever the last connection to hold it left.
 */
class StaleBytesTests {
    private val stale = 0x5A.toByte()
    private val pool = BufferPool(ThreadingMode.MultiThreaded, 8, LentBytes.ROOM, BufferFactory.Default)

    /** The pool holds a buffer another connection filled with [stale]. */
    private fun dirtied() {
        val buffer = pool.acquireRaw(LentBytes.ROOM)
        repeat(buffer.capacity) { buffer.writeByte(stale) }
        pool.releaseRaw(buffer)
    }

    @Test
    fun aReadBufferLentFromThePoolShowsNothingAnotherConnectionLeft() {
        dirtied()
        val lent = LentBytes(EdgePool(pool, IdleBuffers()))
        lent.ready()
        val view = lent.lent()
        // A holder that raises the limit past what was lent reads the buffer's whole capacity.
        view.setLimit(lent.room)
        view.position(0)
        var leaked = 0
        while (view.hasRemaining()) if (view.readByte() != 0.toByte()) leaked++
        assertEquals(0, leaked, "bytes of another connection in front of a reader")
        lent.giveBack()
    }
}
