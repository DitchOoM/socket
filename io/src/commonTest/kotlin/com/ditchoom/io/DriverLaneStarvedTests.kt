@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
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
 * A lane that has no receive chunk to read into tells its machine ([Outlet.readsStarved]), with a flush at the moment it begins and one when
 * a chunk is back, so a machine's wait for the peer's bytes can stop meanwhile.
 */
class DriverLaneStarvedTests {
    /** Keeps every byte offered; says in each flush what its outlet said of reads. */
    private class Keeper : Machine {
        val kept = ArrayList<ByteSegments>()
        val said = ArrayList<Boolean>()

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
            said.add(out.readsStarved)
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
            portion: Portion,
            to: LinkWrites,
        ) = Unit

        override suspend fun finish(to: LinkWrites) = Unit

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() = Unit
    }

    private fun lane(
        machine: Machine,
        wake: LaneWake,
    ): DriverLane {
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 2, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        return DriverLane(machine, NoLink, pool, memory, bounds, wake)
    }

    /** One whole chunk read and kept by the machine. */
    private fun fill(lane: DriverLane) {
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(1)))
        val chunk = "x".repeat(1024)
        lane.readInto.writeText(chunk)
        lane.reads.bytes(chunk.length)
        lane.turn(DriverLane.READ, Nanos(1))
    }

    @Test
    fun aLaneWithEveryChunkHeldTellsItsMachineAtOnceAndWhenOneIsBack() {
        var wakes = 0
        val m = Keeper()
        val l = lane(m, LaneWake { wakes++ })
        l.start(Nanos(0))
        fill(l)
        fill(l)
        assertEquals(0, wakes, "chunks are free: no wake")
        assertEquals(DriverLane.Grant.Starved, l.grantRead(Nanos(2)))
        assertEquals(1, wakes, "a wake when the starving begins")
        assertEquals(DriverLane.Grant.Starved, l.grantRead(Nanos(3)))
        assertEquals(1, wakes, "and not again while it lasts")
        l.turn(DriverLane.WAKE, Nanos(4))
        assertEquals(true, m.said.last(), "the flush of that wake says the lane reads nothing")
        m.kept[0].close()
        l.turn(DriverLane.RECYCLED, Nanos(5))
        assertEquals(false, m.said.last(), "the flush of the turn that a chunk came back in says it reads again")
        assertEquals(DriverLane.Grant.Go, l.grantRead(Nanos(6)))
        assertEquals(1, wakes)
        l.release()
    }
}
