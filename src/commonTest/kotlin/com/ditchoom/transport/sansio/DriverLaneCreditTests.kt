@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.transport.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeString
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.transport.InternalIoApi
import com.ditchoom.transport.io.FactoryChunkMemory
import com.ditchoom.transport.io.ReceiveChunkPool
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A slice the machine keeps with a [Credit] through the pump's inlet: its release, wherever it happens, adds its length
 * to that credit and wakes the lane, and the flush of the turn that wake brings takes it.
 */
class DriverLaneCreditTests {
    /** Keeps every byte offered, with [credit]; takes the credit in each flush. */
    private class Keeper : Machine {
        val credit = Credit()
        val kept = ArrayList<Kept>()
        var taken = 0L
        var flushes = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            kept.add(input.keep(input.bytes.remaining(), credit))
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            flushes++
            taken += credit.take().inWholeBytes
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

    private fun lane(
        machine: Machine,
        wake: LaneWake,
    ): DriverLane {
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        return DriverLane(
            machine,
            NoLink,
            pool,
            memory,
            bounds,
            BufferFactory.Default.allocate(bounds.stagingBytes.bytes),
            BufferFactory.Default.allocate(bounds.stagingBytes.bytes),
            wake,
        )
    }

    private fun deliver(
        lane: DriverLane,
        text: String,
    ) {
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(1)))
        lane.readInto.writeString(text)
        lane.reads.bytes(text.length)
        lane.turn(DriverLane.READ, Nanos(1))
    }

    @Test
    fun aReleaseOutsideATurnWakesTheLaneAndItsFlushTakesTheCredit() {
        var wakes = 0
        val m = Keeper()
        val l = lane(m, LaneWake { wakes++ })
        l.start(Nanos(0))
        deliver(l, "abc")
        deliver(l, "de")
        assertEquals(0, wakes, "nothing released yet")
        assertEquals(0L, m.taken)
        m.kept[0].release()
        m.kept[1].release()
        assertEquals(1, wakes, "one wake for both: the second release finds the first one's credit waiting")
        val before = m.flushes
        l.turn(DriverLane.WAKE, Nanos(2))
        assertEquals(before + 1, m.flushes)
        assertEquals(5L, m.taken)
        l.release()
    }
}
