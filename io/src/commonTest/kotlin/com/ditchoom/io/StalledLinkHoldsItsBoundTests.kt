@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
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
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * In front of a link that takes nothing the pump holds what `Limits.maxQueuedSendBytes` says of linked bodies and its two staging buffers, however
 * often it is asked and however much the machine has: the machine keeps the rest, and gets room only from a write that is over.
 */
class StalledLinkHoldsItsBoundTests {
    /** Has bytes for ever, small ones and bodies, and offers them at every flush until the outlet is full. */
    private class Endless : Machine {
        var small = 0
        var linked = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (true) {
                val body = body()
                if (out.link(body, Mark.EndOfMessage) == Put.Full) {
                    body.close()
                    break
                }
                linked += BODY
            }
            while (true) {
                val room = out.buffer()
                if (room.remaining() == 0) return Next.Idle
                room.writeByte(1)
                small++
                out.cut(Mark.EndOfMessage)
            }
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit

        private fun body(): ByteSegments {
            val bytes = BufferFactory.managed().allocate(BODY.bytes)
            repeat(BODY) { bytes.writeByte(2) }
            bytes.resetForRead()
            return byteSegmentsOfChunk(bytes)
        }
    }

    private object Stalled : ByteLink {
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

    @Test
    fun ofWhatAMachineWritesAndLinks() {
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds =
            DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = STAGING, maxQueuedSendBytes = LINKED.toLong())
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        val machine = Endless()
        val lane = DriverLane(machine, Stalled, pool, memory, bounds, LaneWake { })
        lane.start(Nanos(0))
        assertEquals(DriverLane.Grant.Go, lane.grantWrite(), "the first write is under way, and never ends")
        repeat(100) { lane.turn(DriverLane.WAKE, Nanos(1L + it)) }
        assertEquals(LINKED, machine.linked, "the bodies held, in flight and behind it")
        assertEquals(2 * STAGING, machine.small, "the two staging buffers")
        lane.release()
    }

    private companion object {
        const val STAGING = 256
        const val BODY = 1_024
        const val LINKED = 4 * BODY
    }
}
