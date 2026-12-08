@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.internal.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.internal.io.FactoryChunkMemory
import com.ditchoom.socket.internal.io.ReceiveChunkPool
import com.ditchoom.socket.sansio.LinkReads
import com.ditchoom.socket.sansio.LinkWrites
import com.ditchoom.socket.sansio.PumpLink
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The pump's lane allocates nothing per message in steady state: bytes read into a receive chunk, offered to a session
 * (its in-flight table and its machine), the machine's replies written into staging and handed to the writer as one
 * gather, room coming back. The I/O itself is simulated (a socket's own read and write are not the lane's), so what is
 * measured is exactly the lane. Each round is measured alone and the smallest must be 0 B; `jvmAllocationC1Test` runs
 * it again with C2 off.
 */
class PumpLaneAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Echoes every 8-byte frame. */
    private class Echo : Machine {
        var owed = 0
        var echoed = 0L

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            while (b.remaining() >= FRAME) {
                b.position(b.position() + FRAME)
                owed++
            }
            return Want.atLeast(FRAME)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val buffer = out.buffer()
            while (owed > 0 && buffer.remaining() >= FRAME) {
                buffer.writeLong(echoed)
                echoed++
                owed--
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Echoes : MachineFactory {
        val echo = Echo()

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = echo

        override fun verdict(end: Failure): Failure = end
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

    @Test
    fun aMessageReadOfferedEchoedAndWrittenAllocatesNothing() {
        val echoes = Echoes()
        val session = Session(echoes, Limits.Default, Reconnect.Never)
        val signal = LaneSignal()
        val memory = FactoryChunkMemory(BufferFactory.Default)
        val bounds =
            PumpBounds(
                chunkBytes = 64 * 1024,
                chunks = 16,
                maxMessageBytes = 1L shl 20,
                stagingBytes = 16 * 1024,
                maxQueuedSendBytes =
                    1L shl 20,
            )
        val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { signal.post(PumpLane.RECYCLED) }
        val lane =
            PumpLane(
                session.driven,
                NoLink,
                pool,
                memory,
                bounds,
                BufferFactory.Default.allocate(bounds.stagingBytes),
                BufferFactory.Default.allocate(bounds.stagingBytes),
                LaneWake { signal.post(PumpLane.WAKE) },
            )
        session.driven.opened(LinkInfo.ByteStream, LaneWake { signal.post(PumpLane.WAKE) }, Nanos(0))
        lane.start(Nanos(0))
        val arriving = BufferFactory.Default.allocate(FRAME * BURST)
        for (i in 0 until BURST) arriving.writeLong(i.toLong())
        var now = 0L
        val perRound =
            minBytesPerRound {
                repeat(MESSAGES_PER_ROUND / BURST) {
                    now++
                    check(lane.grantRead(Nanos(now)) == PumpLane.Grant.Go)
                    arriving.position(0)
                    arriving.setLimit(FRAME * BURST)
                    lane.readInto.write(arriving)
                    lane.reads.bytes(FRAME * BURST)
                    lane.turn(PumpLane.READ, Nanos(now))
                    check(lane.grantWrite() == PumpLane.Grant.Go)
                    lane.writes.written()
                    lane.turn(PumpLane.WRITTEN, Nanos(now))
                    signal.take()
                }
            }
        assertEquals(0L, perRound.min(), "bytes per round of $MESSAGES_PER_ROUND messages through the lane: $perRound")
        assertEquals(LanePhase.Open, lane.phase)
        assertEquals((WARM_UP + ROUNDS).toLong() * MESSAGES_PER_ROUND, echoes.echo.echoed, "every message was echoed")
    }

    private fun minBytesPerRound(round: () -> Unit): List<Long> {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().threadId()
        return List(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(id)
            round()
            threads.getThreadAllocatedBytes(id) - before
        }
    }

    private companion object {
        const val FRAME = 8
        const val BURST = 64
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val MESSAGES_PER_ROUND = 8_192
    }
}
