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
        var allocations = 0
        var frees = 0

        override fun allocate(size: Int): PlatformBuffer {
            live++
            allocations++
            return real.allocate(size)
        }

        override fun free(buffer: PlatformBuffer) {
            live--
            frees++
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

    private class Rig {
        val memory = Counting(FactoryChunkMemory(BufferFactory.Default))
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val lane = DriverLane(ReadsAll, LazyLink(), pool, memory, bounds, LaneWake { })

        /** The driver's timer on virtual time: every wake the lane asked for up to [to] happens, at its own time. */
        fun advanceTo(to: Long) {
            while (lane.wakeAt <= to) lane.turn(DriverLane.TIMER, Nanos(lane.wakeAt))
        }

        /** One message of three bytes at [at]: the read is granted, its bytes arrive, the lane consumes them. */
        fun message(at: Long) {
            advanceTo(at)
            assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(at)))
            lane.room.take().writeText("abc")
            lane.reads.bytes(3)
            lane.turn(DriverLane.READ, Nanos(at))
        }

        fun close() {
            lane.release()
            pool.close()
        }
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val IDLE = ReceiveChunkPool.IDLE_BEFORE_TRIM_NANOS
    }

    @Test
    fun aGrantedReadTakesNoChunkUntilItsBytesAreThere() {
        val rig = Rig()
        rig.lane.start(Nanos(0))
        assertEquals(DriverLane.Grant.Go, rig.lane.grantRead(Nanos(1)))
        assertEquals(0, rig.memory.live, "a read waiting for bytes holds no memory")
        rig.lane.room
            .take()
            .writeText("abc")
        assertEquals(1, rig.memory.live, "the chunk is taken when the bytes are there")
        rig.lane.reads.bytes(3)
        rig.lane.turn(DriverLane.READ, Nanos(2))
        assertEquals(true, rig.pool.allHome, "every byte was consumed: the chunk went back")
        rig.close()
    }

    @Test
    fun aBusyConnectionNeverGivesItsChunkMemoryBack() {
        val rig = Rig()
        rig.lane.start(Nanos(0))
        // A message every second for a minute: far past the idle delay in all, never past it between two messages.
        for (second in 1..60) rig.message(second * SECOND)
        assertEquals(1, rig.memory.live, "the chunk memory stayed with the pool between messages")
        assertEquals(1, rig.memory.allocations, "one allocation for sixty messages")
        assertEquals(0, rig.memory.frees, "nothing was given back while the connection was busy")
        rig.close()
    }

    @Test
    fun anIdleConnectionGivesItsChunkMemoryBackOnceAndWorksAgain() {
        val rig = Rig()
        rig.lane.start(Nanos(0))
        rig.message(SECOND)
        assertEquals(1, rig.memory.live)
        assertEquals(SECOND + IDLE, rig.lane.wakeAt, "armed for the idle delay after the last read, once")
        rig.advanceTo(SECOND + IDLE - 1)
        assertEquals(1, rig.memory.live, "not yet")
        rig.advanceTo(SECOND + IDLE)
        assertEquals(0, rig.memory.live, "idle for the delay: every buffer is back with the factory")
        assertEquals(1, rig.memory.frees)
        assertEquals(DriverLane.NEVER, rig.lane.wakeAt, "nothing left to trim: no timer")
        rig.advanceTo(1_000 * SECOND)
        assertEquals(1, rig.memory.frees, "trimmed once, not again")
        rig.message(1_001 * SECOND)
        assertEquals(2, rig.memory.allocations, "the next message took memory again")
        assertEquals(1, rig.memory.live)
        assertEquals(1_001 * SECOND + IDLE, rig.lane.wakeAt, "and idle again after it arms again")
        rig.close()
    }

    @Test
    fun aFireThatCameEarlyArmsOnlyTheRestOfTheWait() {
        val rig = Rig()
        rig.lane.start(Nanos(0))
        rig.message(SECOND)
        val armed = rig.lane.wakeAt
        rig.message(armed - 1)
        assertEquals(armed, rig.lane.wakeAt, "a message does not move the armed time")
        rig.advanceTo(armed)
        assertEquals(1, rig.memory.live, "the connection read just before: no trim")
        assertEquals(armed - 1 + IDLE, rig.lane.wakeAt, "armed for the rest, measured from the last read")
        rig.advanceTo(armed - 1 + IDLE)
        assertEquals(0, rig.memory.live)
        rig.close()
    }

    @Test
    fun aReadWaitingWhenTheTrimFiresTakesItsChunkAfterwards() {
        val rig = Rig()
        rig.lane.start(Nanos(0))
        rig.message(SECOND)
        assertEquals(DriverLane.Grant.Go, rig.lane.grantRead(Nanos(2 * SECOND)))
        rig.advanceTo(SECOND + IDLE)
        assertEquals(0, rig.memory.live, "the read waits, the memory is back")
        rig.lane.room
            .take()
            .writeText("abc")
        rig.lane.reads.bytes(3)
        rig.lane.turn(DriverLane.READ, Nanos(SECOND + IDLE + 1))
        assertEquals(1, rig.memory.live)
        assertEquals(true, rig.pool.allHome)
        rig.close()
    }
}
