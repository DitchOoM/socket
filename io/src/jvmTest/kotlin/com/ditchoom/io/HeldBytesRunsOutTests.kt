@file:OptIn(InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.chunk.HeldBytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the views a frame detector takes of held bytes cost the pool they come from: its own count of runs out. */
class HeldBytesRunsOutTests {
    private val pool =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)

    private fun BufferPool.out(): Long = stats().let { it.poolMisses - it.currentPoolSize }

    private fun held(): Pair<com.ditchoom.buffer.PlatformBuffer, HeldBytes> {
        val run = pool.allocate(64.bytes)
        for (i in 0 until 32) run.writeByte(i.toByte())
        run.resetForRead()
        return run to HeldBytes(run)
    }

    @Test
    fun peekBufferScopedOfPooledBytes() {
        val (run, bytes) = held()
        bytes.peekBufferScoped(0, 4) { remaining() }
        run.freeNativeMemory()
        assertEquals(0L, pool.out(), "a peeked view left the run out")
    }

    @Test
    fun readBufferOfPooledBytes() {
        val (run, bytes) = held()
        bytes.readBuffer(4)
        run.freeNativeMemory()
        assertEquals(0L, pool.out(), "a read view left the run out")
    }

    @Test
    fun readSegmentsOfPooledBytesClosed() {
        val (run, bytes) = held()
        bytes.readSegments(4).close()
        run.freeNativeMemory()
        assertEquals(0L, pool.out(), "read segments, closed, left the run out")
    }

    @Test
    fun readBufferScopedOfPooledBytes() {
        val (run, bytes) = held()
        bytes.readBufferScoped(4) { remaining() }
        run.freeNativeMemory()
        assertEquals(0L, pool.out(), "a scoped view left the run out")
    }

    @Test
    fun theViewsHoldTheBytesAskedForAndMoveThePositionAsReadsDo() {
        val (run, bytes) = held()
        assertEquals(listOf<Byte>(2, 3, 4), bytes.peekBufferScoped(2, 3) { List(remaining()) { readByte() } })
        assertEquals(listOf(2, 0), listOf(30, 32).map { bytes.peekBufferScoped(it, 4) { remaining() } }, "as many as have come")
        assertEquals(0, run.position(), "a peek moves nothing")
        val read = bytes.readBuffer(4)
        assertEquals(listOf<Byte>(0, 1, 2, 3), List(4) { read.readByte() })
        assertEquals(4, run.position())
        assertEquals(1, bytes.readBufferScoped(1) { readByte().toInt() - 3 }.also { assertEquals(5, run.position()) })
        run.freeNativeMemory()
    }
}
