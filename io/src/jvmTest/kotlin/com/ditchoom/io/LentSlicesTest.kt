@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A slice of the lent bytes is as lent as they are: valid for the call that took it. Read in a later call it is refused
 * ([LentAfterScope]) rather than showing whatever the chunk holds by then, and it holds no share of the chunk's run, so a
 * machine that forgot it leaves nothing out of the pool.
 */
class LentSlicesTest {
    private val runs =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = 8192.bytes, factory = BufferFactory.Default)

    private fun BufferPool.out(): Long = stats().let { it.poolMisses - it.currentPoolSize }

    /** Slices what it is first offered and keeps the slice; reads nothing else. Later offers are only consumed. */
    private class Slices : Machine {
        var held: ReadBuffer? = null

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (held == null) held = input.bytes.slice()
            input.bytes.position(input.bytes.limit())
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

    private val staging = ArrayList<com.ditchoom.buffer.PlatformBuffer>()

    private fun lane(machine: Machine): Pair<DriverLane, ReceiveChunkPool> {
        val memory = FactoryChunkMemory(runs)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val chunks = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val a = runs.allocate(bounds.stagingBytes.bytes)
        val b = runs.allocate(bounds.stagingBytes.bytes)
        staging += listOf(a, b)
        return DriverLane(machine, NoSendLink, chunks, memory, bounds, a, b, LaneWake { }) to chunks
    }

    private fun DriverLane.deliver(
        text: String,
        at: Long,
    ) {
        assertEquals(DriverLane.Grant.Go, grantRead(Nanos(at)))
        readInto.writeText(text)
        reads.bytes(text.length)
        turn(DriverLane.READ, Nanos(at))
    }

    @Test
    fun aSliceKeptPastTheCallThatTookItIsRefusedWhenReadLater() {
        val machine = Slices()
        val (lane, chunks) = lane(machine)
        lane.start(Nanos(0))
        lane.deliver("abc", 1)
        val held = machine.held!!
        lane.deliver("def", 2)
        assertFailsWith<LentAfterScope> { held.readByte() }
        lane.reads.bytes(0)
        lane.release()
        chunks.close()
        staging.forEach { it.freeNativeMemory() }
    }

    @Test
    fun aSliceTheMachineForgotHoldsNoRunOfThePool() {
        val machine = Slices()
        val (lane, chunks) = lane(machine)
        lane.start(Nanos(0))
        lane.deliver("abc", 1)
        lane.reads.bytes(0)
        lane.release()
        chunks.close()
        staging.forEach { it.freeNativeMemory() }
        assertEquals(0L, runs.out(), "a slice of the lent bytes held its chunk's run out of the pool")
    }
}
