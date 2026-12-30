@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration

/** The bound counts what is really held ([assertBoundIsHeld]): of a link's unsent writes and of the datagrams it reads into. */
class BoundsCountWhatIsHeldTest {
    /** Messages of a little more than a third of a run: each run holds two, and a third of it is empty. */
    private object OverAThirdOfARun : Codec<Int> {
        const val SIZE = 5_500
        override val wireSize: WireSize = WireSize.exact(SIZE.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) = repeat(SIZE) { buffer.writeByte(value.toByte()) }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = error("only written")
    }

    /** A peer that takes nothing until [opened]. */
    private class StuckRoute : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        val opened = CompletableDeferred<Unit>()

        override fun now(bytes: ReadBuffer): Any = NotNow

        override fun nowGroup(buffers: List<ReadBuffer>): Any = NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = opened.await()

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = opened.await()
    }

    @Test
    fun ofWritesToAPeerThatTakesNothing() =
        runTest {
            val held = HeldMemory()
            val budget = SendBudget.Default
            val route = StuckRoute()
            val sends = ChunkedSends(route, { throw it }, { held }, { budget }, StandardTestDispatcher(testScheduler))
            val out =
                object : ByteOut {
                    override val writePolicy: Deadline = Deadline.UntilClosed
                    override val scopedSends: ScopedSends = sends
                }
            // One message may carry the total past the high mark, and it lies in a run of its own.
            assertBoundIsHeld("a link's unsent writes", held, bound = budget.highBytes.bytes, beside = budget.runBytes.bytes) {
                val writer = launch { repeat(200) { out.write(it, OverAThirdOfARun).fold({}, { fail("$it") }) } }
                advanceUntilIdle()
                route.opened.complete(Unit)
                advanceUntilIdle()
                writer.join()
                sends.closeAfterFlush(Deadline.UntilClosed) { }
                advanceUntilIdle()
            }
            assertEquals(0.bytes, held.now)
        }

    @Test
    fun ofTheDatagramsAnInboxReadsInto() {
        val held = HeldMemory()
        assertBoundIsHeld("an inbox of 64 slots of 1,500 bytes", held, bound = (64 * 1_500).bytes) {
            DatagramInbox(held, capacity = 64, slotBytes = 1_500).free()
        }
        assertEquals(0.bytes, held.now)
    }

    /** A connection's receive chunks, every one of them lent, from a pool whose own runs are sixteen times as large. */
    @Test
    fun ofTheChunksALinkReadsInto() {
        val held = HeldMemory()
        val runs = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 0, defaultBufferSize = 64.KiB, factory = held)
        val chunks = ReceiveChunkPool(chunkSize = 4_096, capacity = 16, memory = FactoryChunkMemory(runs))
        assertBoundIsHeld("sixteen receive chunks of 4 KiB", held, bound = 64.KiB) {
            repeat(17) { chunks.acquire({ }, { }, { }) }
        }
    }
}
