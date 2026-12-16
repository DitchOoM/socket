@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A write of several runs (what a larger `socket.write { }` builds) goes over the lane as linked runs, each through a view of
 * its own. Whatever becomes of the write (done, failed, or cut short by the link ending), the views and the runs go back to
 * the pool they came from: its own count of runs out is zero, and the bytes the link was handed were the bytes written.
 */
class LinkedWriteRunsOutTests {
    private val runBytes = 1024
    private val total = 3 * runBytes + 100
    private val body =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = runBytes.bytes, factory = BufferFactory.Default)
    private val other =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = 1024.bytes, factory = BufferFactory.Default)

    private fun BufferPool.out(): Long = stats().let { it.poolMisses - it.currentPoolSize }

    private fun pattern(i: Int): Byte = (i * 7 + 3).toByte()

    /** Links one write of [total] bytes, over several runs, on its first flush. */
    private inner class Sender : Machine {
        var runs = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (runs != 0) return Next.Idle
            val chain = ChainedWriteBuffer(body)
            for (i in 0 until total) chain.writeByte(pattern(i))
            val segments = byteSegmentsOf(chain.sealHandle())
            segments.forEachRun { runs++ }
            assertTrue(runs > 1, "the write must be of several runs, was $runs")
            assertEquals(Put.Taken, out.link(segments, Mark.EndOfMessage))
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Rig(
        val lane: DriverLane,
        val chunks: ReceiveChunkPool,
        val staged: List<com.ditchoom.buffer.PlatformBuffer>,
    ) {
        fun close() {
            lane.release()
            chunks.close()
            staged.forEach { it.freeNativeMemory() }
        }
    }

    private fun rig(machine: Machine): Rig {
        val memory = FactoryChunkMemory(other)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 1 shl 20)
        val chunks = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val a = other.allocate(bounds.stagingBytes.bytes)
        val b = other.allocate(bounds.stagingBytes.bytes)
        val lane = DriverLane(machine, NoSendLink, chunks, memory, bounds, a, b, LaneWake { })
        lane.start(Nanos(0))
        return Rig(lane, chunks, listOf(a, b))
    }

    /** The bytes of the write granted, as the link reads them. */
    private fun DriverLane.granted(): ByteArrayBuilder {
        val seen = ByteArrayBuilder()
        for (segment in writeSegments) {
            val at = segment.position()
            while (segment.remaining() > 0) seen.add(segment.readByte())
            segment.position(at)
        }
        return seen
    }

    private class ByteArrayBuilder {
        val bytes = ArrayList<Byte>()

        fun add(b: Byte) {
            bytes.add(b)
        }
    }

    private fun DriverLane.assertWritten(seen: ByteArrayBuilder) {
        assertEquals(total, seen.bytes.size, "the link was handed the wrong number of bytes")
        for (i in 0 until total) assertEquals(pattern(i), seen.bytes[i], "byte $i of the write")
    }

    @Test
    fun aCompletedWriteOfSeveralRunsGivesEveryRunBack() {
        val machine = Sender()
        val rig = rig(machine)
        assertEquals(DriverLane.Grant.Go, rig.lane.grantWrite())
        rig.lane.assertWritten(rig.lane.granted())
        rig.lane.writes.written()
        rig.lane.turn(DriverLane.WRITTEN, Nanos(1))
        assertEquals(0L, body.out(), "a completed write left runs out before the lane was released")
        rig.close()
        assertEquals(0L, body.out())
    }

    @Test
    fun aFailedWriteOfSeveralRunsGivesEveryRunBack() {
        val rig = rig(Sender())
        assertEquals(DriverLane.Grant.Go, rig.lane.grantWrite())
        rig.lane.assertWritten(rig.lane.granted())
        rig.lane.writes.ended(End.WeFinished)
        rig.lane.turn(DriverLane.WRITTEN, Nanos(1))
        rig.close()
        assertEquals(0L, body.out(), "a failed write left runs out")
    }

    @Test
    fun aCancelledWriteOfSeveralRunsGivesEveryRunBack() {
        val rig = rig(Sender())
        assertEquals(DriverLane.Grant.Go, rig.lane.grantWrite())
        rig.lane.assertWritten(rig.lane.granted())
        // The link ends with the write still granted: the driver stops the writer, then releases the lane.
        rig.lane.linkEnded(End.WeFinished, Nanos(1))
        rig.close()
        assertEquals(0L, body.out(), "a write cut short left runs out")
    }

    @Test
    fun aWriteQueuedButNeverGrantedGivesEveryRunBack() {
        val rig = rig(Sender())
        rig.close()
        assertEquals(0L, body.out(), "a queued write left runs out")
    }
}

internal object NoSendLink : ByteLink {
    override val info: com.ditchoom.sansio.LinkInfo get() = com.ditchoom.sansio.LinkInfo.ByteStream

    override suspend fun read(
        into: com.ditchoom.buffer.WriteBuffer,
        to: LinkReads,
    ) = Unit

    override suspend fun write(
        segments: List<com.ditchoom.buffer.ReadBuffer>,
        to: LinkWrites,
    ) = Unit

    override suspend fun finish(to: LinkWrites) = Unit

    override fun stop(code: com.ditchoom.outcome.EndCode) = Unit

    override suspend fun abort(code: com.ditchoom.outcome.EndCode) = Unit

    override suspend fun close() = Unit
}
