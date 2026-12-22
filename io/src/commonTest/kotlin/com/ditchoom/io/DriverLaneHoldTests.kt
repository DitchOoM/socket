@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A machine that holds its input because the outlet is full (a peer that does not read: what an HTTP/2 server does at its owed answers)
 * is not spinning: nothing it could do changes until a write finishes, so the lane waits for that, for any other event, or for the
 * machine's own deadline. It neither gives the held bytes back in a loop nor ends the link as a spin. With room available a hold that
 * moves nothing is still the machine's bug (`DriverLaneSpinTests`).
 */
class DriverLaneHoldTests {
    private val unit = 9
    private val deadline = 1_000L

    /**
     * Reads one byte as one request, owes a [unit]-byte answer for it, and holds its input once two answers are owed. [onFlush] writes
     * the answers that fit; with answers owed and none written it asks to be woken at [deadline] and, past it, resets the link.
     */
    private inner class Answerer : Machine {
        var owed = 0
        var read = 0
        var written = 0
        var offers = 0
        var flushes = 0
        var ended: Failure? = null

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            offers++
            if (owed >= 2) return Want.Hold
            input.bytes.readByte()
            read++
            owed++
            return Want.atLeast(1.bytes)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            flushes++
            val buffer = out.buffer()
            while (owed > 0 && buffer.remaining() >= unit) {
                for (i in 0 until unit) buffer.writeByte(1)
                owed--
                written++
            }
            if (owed == 0) return Next.Idle
            if (now.raw >= deadline) return Next.abort(EndCode.None)
            return Next.wakeAt(Nanos(deadline))
        }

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

    // Staging of 16 bytes: one answer fits, the second never does while the first is staged or in flight.
    private fun lane(machine: Machine): DriverLane {
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds = DriveBounds(chunkBytes = 1024, chunks = 4, maxMessageBytes = 4096, stagingBytes = 16, maxQueuedSendBytes = 4096)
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
        at: Long,
    ) {
        assertEquals(DriverLane.Grant.Go, lane.grantRead(Nanos(at)))
        lane.readInto.writeText(text)
        lane.reads.bytes(text.length)
        lane.turn(DriverLane.READ, Nanos(at))
    }

    @Test
    fun aHoldBecauseTheOutletIsFullWaitsForAWriteInsteadOfSpinning() {
        val m = Answerer()
        val l = lane(m)
        l.start(Nanos(0))
        deliver(l, "abcd", at = 1)
        assertEquals(LanePhase.Open, l.phase, "a peer that is merely slow to read is not a spin: ${l.end}")
        assertTrue(m.offers < 20 && m.flushes < 20, "the held bytes were offered ${m.offers} times, flushed ${m.flushes}")
        assertEquals(3, m.read, "three requests read, the last held")
        assertEquals(1, m.written, "one answer written, the outlet is full")
        assertEquals(DriverLane.Grant.No, l.grantRead(Nanos(1)), "reading stays held: the peer is pushed back")
        assertEquals(deadline, l.wakeAt, "the machine's own deadline is still the wake")
        // The write goes out; the room is back and the lane goes on, with the same bytes and no more offers than the work needs.
        assertEquals(DriverLane.Grant.Go, l.grantWrite())
        l.writes.written()
        l.turn(DriverLane.WRITTEN, Nanos(2))
        assertEquals(LanePhase.Open, l.phase)
        assertEquals(4, m.read, "everything the peer sent was read once the reader started reading again")
        assertEquals(2, m.written)
        assertTrue(m.offers < 20 && m.flushes < 20, "offers ${m.offers}, flushes ${m.flushes}")
        l.release()
    }

    @Test
    fun aPeerThatNeverReadsIsEndedByTheMachinesDeadlineNotBySpin() {
        val m = Answerer()
        val l = lane(m)
        l.start(Nanos(0))
        deliver(l, "abcd", at = 1)
        assertEquals(LanePhase.Open, l.phase, "${l.end}")
        val offersBefore = m.offers
        // No write ever finishes. The deadline comes: the machine decides, and it is the machine's reason that ends the lane.
        l.turn(DriverLane.TIMER, Nanos(deadline))
        assertEquals(LanePhase.Aborted, l.phase)
        assertIs<End.WeReset>(l.end, "ended for the machine's reason, was ${l.end}")
        assertTrue(m.offers - offersBefore <= 2, "one event is one offer, was ${m.offers - offersBefore}")
        l.release()
    }

    @Test
    fun anUnrelatedEventOffersTheHeldBytesOnceAndWaitsAgain() {
        val m = Answerer()
        val l = lane(m)
        l.start(Nanos(0))
        deliver(l, "abcd", at = 1)
        val offers = m.offers
        l.turn(DriverLane.WAKE, Nanos(2))
        assertEquals(LanePhase.Open, l.phase)
        assertEquals(offers + 1, m.offers, "one offer for the event, no loop")
        assertEquals(DriverLane.Grant.No, l.grantRead(Nanos(2)))
        l.release()
    }
}
