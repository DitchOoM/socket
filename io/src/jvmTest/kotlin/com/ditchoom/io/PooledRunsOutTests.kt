@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the lane and its chunk pool take from a pool they give back: the pool's own count of runs out is zero once they are
 * done. A view of a pooled buffer holds a share of its run, so freeing the buffer alone leaves the run out for good.
 */
class PooledRunsOutTests {
    /** A pool of runs the size of a chunk, so nothing is cut: only the shares a view takes are in question. */
    private fun runs(size: Int) =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = size.bytes, factory = BufferFactory.Default)

    private fun BufferPool.out(): Long = stats().let { it.poolMisses - it.currentPoolSize }

    @Test
    fun aChunkCutFromALargerRunGivesTheWholeRunBack() {
        val pool = runs(65536)
        val memory = FactoryChunkMemory(pool)
        val chunk = memory.allocate(4096)
        assertEquals(1L, pool.out())
        memory.free(chunk)
        assertEquals(0L, pool.out(), "a chunk cut from a 64 KiB run left the run out")
    }

    @Test
    fun theViewsOfAKeptChunkGoBackWithThePool() {
        val pool = runs(1024)
        val chunks = ReceiveChunkPool(1024, 2, FactoryChunkMemory(pool)) { }
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText("abc")
        chunk.keep(0, 3).close()
        chunk.release()
        chunks.close()
        assertEquals(0L, pool.out(), "the view a kept slice reads through left its run out")
    }

    private class Keeper : Machine {
        val kept = ArrayList<ByteSegments>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            kept.add(input.keep(input.bytes.remaining()))
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            out.buffer().writeText("out")
            out.cut(Mark.EndOfMessage)
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private object NoLink : ByteLink {
        override val info: LinkInfo get() = LinkInfo.ByteStream

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ) = Unit

        override suspend fun write(
            segments: List<ReadBuffer>,
            to: LinkWrites,
        ) = Unit

        override suspend fun finish(to: LinkWrites) = Unit

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    @Test
    fun aLaneThatReadAndWroteGivesEveryRunBackWhenItIsReleased() {
        val pool = runs(1024)
        val memory = FactoryChunkMemory(pool)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val chunks = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val stagingA = pool.allocate(bounds.stagingBytes.bytes)
        val stagingB = pool.allocate(bounds.stagingBytes.bytes)
        val machine = Keeper()
        val lane = DriverLane(machine, NoLink, chunks, memory, bounds, stagingA, stagingB, LaneWake { })
        lane.start(Nanos(0))
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(1)))
        lane.readInto.writeText("abc")
        lane.reads.bytes(3)
        lane.turn(DriverLane.READ, Nanos(1))
        machine.kept.forEach { it.close() }
        assertEquals(DriverLane.Grant.Go, lane.grantWrite())
        lane.release()
        chunks.close()
        stagingA.freeNativeMemory()
        stagingB.freeNativeMemory()
        assertEquals(0L, pool.out(), "the lane's views of its chunks and staging left runs out")
    }
}
