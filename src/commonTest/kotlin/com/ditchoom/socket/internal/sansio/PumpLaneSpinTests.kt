@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.internal.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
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
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.internal.io.FactoryChunkMemory
import com.ditchoom.socket.internal.io.ReceiveChunkPool
import com.ditchoom.socket.sansio.LinkReads
import com.ditchoom.socket.sansio.LinkWrites
import com.ditchoom.socket.sansio.PumpLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A machine that breaks the contract's Spin rule fails loudly in the pump: the lane ends, the link is reset, and the
 * machine is told a typed protocol violation naming the answer that spun, instead of waiting quietly for an event.
 */
class PumpLaneSpinTests {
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

    private object NoLink : PumpLink {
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

    private fun lane(machine: Machine): PumpLane {
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds = PumpBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 1024, maxQueuedSendBytes = 4096)
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { }
        return PumpLane(
            machine,
            NoLink,
            pool,
            memory,
            bounds,
            BufferFactory.Default.allocate(bounds.stagingBytes),
            BufferFactory.Default.allocate(bounds.stagingBytes),
            LaneWake { },
        )
    }

    private fun deliver(
        lane: PumpLane,
        text: String,
    ) {
        assertEquals(PumpLane.Grant.Go, lane.grantRead(Nanos(1)))
        lane.readInto.writeString(text)
        lane.reads.bytes(text.length)
        lane.turn(PumpLane.READ, Nanos(1))
    }

    private fun assertSpun(
        lane: PumpLane,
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
