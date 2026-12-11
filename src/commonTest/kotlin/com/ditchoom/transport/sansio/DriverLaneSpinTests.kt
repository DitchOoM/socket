@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.transport.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeString
import com.ditchoom.outcome.End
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
import com.ditchoom.transport.InternalIoApi
import com.ditchoom.transport.io.FactoryChunkMemory
import com.ditchoom.transport.io.ReceiveChunkPool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A machine that breaks the contract's Spin rule fails loudly in the pump: the lane ends, the link is reset, and the
 * machine is told a typed protocol violation naming the answer that spun, instead of waiting quietly for an event.
 */
class DriverLaneSpinTests {
    /**
     * Answers [want] to every offer, reading nothing, and [next] to every flush ([beforeBytes] until it was first
     * offered bytes). Records the end it was told.
     */
    private class Spinner(
        private val want: Want,
        private val next: Next,
        private val beforeBytes: Next,
    ) : Machine {
        var ended: Failure? = null
        private var offered = false

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            offered = true
            return want
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = if (offered) next else beforeBytes

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            ended = end
        }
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

    private fun lane(machine: Machine): DriverLane {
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
            LaneWake { },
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

    private fun assertSpun(
        lane: DriverLane,
        machine: Spinner,
        detail: (Any) -> Unit,
    ) {
        assertEquals(LanePhase.Aborted, lane.phase, "the lane ends and the link is reset")
        val end = lane.end
        assertIs<End.Violated>(end, "a spin is a protocol violation, was $end")
        detail(end)
        assertEquals(end, machine.ended, "the machine is told the same end")
        lane.release()
    }

    @Test
    fun aReofferAskedAgainAfterOneThatReadNothingEndsTheLane() {
        val m = Spinner(Want.More, Next.Reoffer, beforeBytes = Next.Idle)
        val l = lane(m)
        l.start(Nanos(0))
        deliver(l, "xy")
        assertSpun(l, m) { assertIs<ReofferSpin>(it, "the end names the rule broken: $it") }
    }

    @Test
    fun aReofferAskedAgainWithNothingUnreadEndsTheLane() {
        val m = Spinner(Want.More, Next.Reoffer, beforeBytes = Next.Reoffer)
        val l = lane(m)
        l.start(Nanos(0))
        assertSpun(l, m) { assertIs<ReofferSpin>(it, "the end names the rule broken: $it") }
    }

    @Test
    fun aHoldAnsweredForeverWithBytesUnreadEndsTheLane() {
        val m = Spinner(Want.Hold, Next.Idle, beforeBytes = Next.Idle)
        val l = lane(m)
        l.start(Nanos(0))
        deliver(l, "xy")
        assertSpun(l, m) { assertIs<HoldSpin>(it, "the end names the rule broken: $it") }
    }
}
