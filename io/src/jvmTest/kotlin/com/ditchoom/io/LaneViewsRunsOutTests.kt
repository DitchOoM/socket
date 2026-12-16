@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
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
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * The views the lane takes of a one-off (oversize) chunk go back when it moves off that chunk, and never while a read is
 * still granted into them: the lane moves only in [DriverLane.grantRead], which grants nothing while a read is out, so the
 * reader's view is the lane's until the read is reported.
 */
class LaneViewsRunsOutTests {
    private val runs =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 64, defaultBufferSize = 8192.bytes, factory = BufferFactory.Default)

    private fun BufferPool.out(): Long = stats().let { it.poolMisses - it.currentPoolSize }

    /** Asks for [ask] bytes once it has seen any, then takes everything it is offered. */
    private class Wants(
        private val ask: Int,
    ) : Machine {
        private var asked = false

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (!asked) {
                asked = true
                return Want.atLeast(ask.bytes)
            }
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

    @Test
    fun anOversizeChunksViewsAreKeptWhileAReadIsOutAndGivenBackWhenTheLaneMovesOn() {
        val memory = FactoryChunkMemory(runs)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val chunks = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val a = runs.allocate(bounds.stagingBytes.bytes)
        val b = runs.allocate(bounds.stagingBytes.bytes)
        val lane = DriverLane(Wants(2000), NoSendLink, chunks, memory, bounds, a, b, LaneWake { })
        lane.start(Nanos(0))
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(1)))
        lane.readInto.writeText("abc")
        lane.reads.bytes(3)
        lane.turn(DriverLane.READ, Nanos(1))
        // The machine wants 2000 bytes in one piece: the lane moves to a one-off chunk for them.
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(2)))
        val into = lane.readInto
        // A read is out: no other grant, so no move, and the view it writes through is still the lane's.
        assertEquals(DriverLane.Grant.No, lane.grantRead(Nanos(2)))
        assertSame(into, lane.readInto)
        into.writeText("x".repeat(1997))
        lane.reads.bytes(1997)
        lane.turn(DriverLane.READ, Nanos(3))
        // Everything was read: the next read starts in a pooled chunk, and the one-off chunk's views go back.
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(4)))
        assertNotSame(into, lane.readInto)
        lane.reads.bytes(0)
        lane.release()
        chunks.close()
        a.freeNativeMemory()
        b.freeNativeMemory()
        assertEquals(0L, runs.out(), "the views of a one-off chunk left its run out")
    }
}
