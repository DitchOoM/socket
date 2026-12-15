@file:OptIn(InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.buffer.pool.segmentsRunSlice
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A run the connection's own memory made is queued where it lies: the address quiche reads is the run's, and nothing is copied or allocated for it. */
class StreamOutboxAdoptTests {
    /** The connection's memory: native pool memory that counts what the queue asks it for. */
    private class CountingMemory(
        private val inner: BufferFactory = BufferPool.io,
    ) : BufferFactory by inner {
        var allocations = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            allocations++
            return inner.allocate(size, byteOrder)
        }
    }

    private val memory = CountingMemory()
    private val host = TestOutboxHost(bufferFactory = memory)
    private val outbox = StreamOutbox(host, QuicStreamId(0), SenderGate())

    @AfterTest
    fun letGo() = outbox.letGo()

    private fun built(
        size: Int,
        from: Int = 0,
    ): ByteSegments {
        val chain = ChainedWriteBuffer(BufferPool.io)
        for (i in 0 until size) chain.writeByte((from + i).toByte())
        return byteSegmentsOf(chain.sealHandle())
    }

    /** The adoption the stream makes for [run] of [segments], by hand. */
    private fun adopt(
        segments: ByteSegments,
        run: Int,
    ): Queued {
        var length = 0
        var at = 0
        var address = 0L
        segments.forEachRun {
            if (at++ == run) {
                length = it.remaining()
                address = it.nativeMemoryAccess!!.nativeAddress + it.position()
            }
        }
        val kept = AdoptedRun(segmentsRunSlice(handleOf(segments), run, 0, length), address, length.toLong())
        val queued = outbox.adopt(kept)
        if (queued !== Queued.All) kept.freeNativeMemory()
        return queued
    }

    @Test
    fun aRunOfTheLinksOwnMemoryIsQueuedWhereItLiesAndTheSegmentsMayCloseAtOnce() {
        val open = openSegmentCount()
        val segments = built(5_000)
        var source = 0L
        segments.forEachRun { source = it.nativeMemoryAccess!!.nativeAddress.toLong() + it.position() }
        assertSame(Queued.All, adopt(segments, 0))
        // The caller's write closes its segments: the queue's own reference keeps the memory.
        segments.close()
        assertEquals(open, openSegmentCount())
        assertEquals(0, memory.allocations, "nothing was allocated to copy into")
        assertEquals(5_000, outbox.queued())
        assertEquals(GateEntry.In, outbox.loopEnters())
        try {
            assertEquals(5_000, outbox.headPiece())
            assertEquals(source, outbox.headAddress(), "quiche reads the run's own bytes")
            val read = ByteArray(5_000) { UnsafeMemory.getByte(outbox.headAddress() + it) }
            assertTrue(read.indices.all { read[it] == it.toByte() })
            outbox.handed(5_000)
        } finally {
            outbox.loopLeaves()
        }
    }

    @Test
    fun adoptedRunsKeepTheirOrderWithCopiedBytesAroundThem() {
        val before = BufferFactory.managed().wrap(ByteArray(10) { (100 + it).toByte() })
        assertSame(Queued.All, outbox.queue(before, 0, WriteEnd.More))
        val segments = built(300, from = 0)
        assertSame(Queued.All, adopt(segments, 0))
        segments.close()
        val after = BufferFactory.managed().wrap(ByteArray(10) { (200 + it).toByte() })
        assertSame(Queued.All, outbox.queue(after, 0, WriteEnd.More))
        val got = ArrayList<Byte>()
        assertEquals(GateEntry.In, outbox.loopEnters())
        try {
            while (true) {
                val piece = outbox.headPiece()
                if (piece == 0) break
                val at = outbox.headAddress()
                repeat(piece) { got.add(UnsafeMemory.getByte(at + it)) }
                outbox.handed(piece)
            }
        } finally {
            outbox.loopLeaves()
        }
        val expected = (100 until 110) + (0 until 300) + (200 until 210)
        assertEquals(expected.map { it.toByte() }, got)
    }

    @Test
    fun aQueueWithoutASlotLeavesTheRunToTheCaller() {
        var queued = 0
        while (true) {
            val segments = built(10)
            if (adopt(segments, 0) !== Queued.All) {
                // Refused: the segments are still whole and the memory is the caller's to close.
                segments.close()
                break
            }
            segments.close()
            queued++
            assertTrue(queued <= SEND_SLOTS, "the bound holds")
        }
        assertEquals(SEND_SLOTS, queued)
    }

    @Test
    fun managedMemoryIsNotAdoptedItIsCopied() {
        val managed = BufferFactory.managed().wrap(ByteArray(64) { it.toByte() })
        val segments = foreignByteSegments(listOf(managed)) { }
        var native: Any? = "unset"
        segments.forEachRun { native = it.nativeMemoryAccess }
        assertEquals(null, native, "a managed run has no address to send from")
        segments.close()
    }
}
