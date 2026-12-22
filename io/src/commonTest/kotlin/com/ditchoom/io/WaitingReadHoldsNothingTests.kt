@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.ChunkMemory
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
 * A link that can wait for bytes without a buffer holds no receive chunk, no staging memory and no pooled memory while it waits:
 * the chunk is taken when the bytes are there, and goes back (its memory with it) once they are all consumed.
 */
class WaitingReadHoldsNothingTests {
    /** Counts the buffers taken from and given back to the factory. */
    private class Counting(
        private val real: ChunkMemory,
    ) : ChunkMemory {
        var live = 0

        override fun allocate(size: Int): PlatformBuffer {
            live++
            return real.allocate(size)
        }

        override fun free(buffer: PlatformBuffer) {
            live--
            real.free(buffer)
        }
    }

    private object ReadsAll : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            input.bytes.let { it.position(it.limit()) }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class LazyLink : ByteLink {
        override val info: LinkInfo get() = LinkInfo.ByteStream
        override val readsWithoutBuffer: Boolean get() = true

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
    fun aGrantedReadTakesNoChunkUntilItsBytesAreThere() {
        val memory = Counting(FactoryChunkMemory(BufferFactory.Default))
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val lane = DriverLane(ReadsAll, LazyLink(), pool, memory, bounds, LaneWake { })
        lane.start(Nanos(0))
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(1)))
        assertEquals(0, memory.live, "a read waiting for bytes holds no memory")
        lane.room.waiting()
        val into = lane.room.take()
        assertEquals(1, memory.live, "the chunk is taken when the bytes are there")
        into.writeText("abc")
        lane.reads.bytes(3)
        lane.turn(DriverLane.READ, Nanos(2))
        assertEquals(true, pool.allHome, "every byte was consumed: the chunk went back")
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(3)))
        lane.room.waiting()
        assertEquals(0, memory.live, "the next wait gave the pool's memory back")
        lane.release()
        pool.close()
    }
}
