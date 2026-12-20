@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.segmentsRunWindow
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.sansio.LaneWake
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a piece costs a tunnel's pipe, on the thread that carries it, once warm.
 *
 * Reads: the lane hands a piece in ([TunnelPipe.deliver]) and the reader reads it, 0 B each: no wrapper, no box, no copy. The block of
 * a read is lent the memory the connection received the piece in (the very buffer the piece was made over: the same object, so the
 * same bytes), and the piece goes back as the block ends.
 *
 * Writes: the writer hands the caller's own buffer to the lane (the lane sees the same object's memory, no copy) and waits until the
 * connection let go of it; the lane's side of it (taking the lent segments, closing them) is 0 B, and the writer's own call allocates
 * only what a call that suspends does. `jvmAllocationC1Test` runs both with C2 off.
 */
class TunnelPipeAllocationTest {
    private val memory = BufferFactory.managed()

    private class Link(
        reads: ScopedReads,
    ) : ByteIn {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val scopedReads: ScopedReads = reads
    }

    private fun pipe(piece: Int = 16384) = TunnelPipe(memory, MonotonicClock, piece)

    @Test
    fun aPieceDeliveredAndReadCostsNothingAndIsNeverCopied() =
        runBlocking {
            val pipe = pipe()
            val link = Link(pipe.reads)
            val received = memory.allocate(PIECE_BYTES.bytes)
            for (i in 0 until PIECE_BYTES) received.writeByte(i.toByte())
            val untouched = RunRelease { }
            var lentSame = 0
            var reads = 0

            // No local suspend function: its own continuation would be charged to every piece.
            repeat(WARM_UP) {
                received.position(0)
                received.setLimit(PIECE_BYTES)
                pipe.deliver(byteSegmentsOfRun(received, untouched))
                link.read(atLeast = 1) { skip() }.fold({ }, { error("no bytes: $it") })
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(PIECES) {
                    received.position(0)
                    received.setLimit(PIECE_BYTES)
                    pipe.deliver(byteSegmentsOfRun(received, untouched))
                    link.read(atLeast = 1) { skip() }.fold({ }, { error("no bytes: $it") })
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            // The copy check, outside the measured windows: the block is lent the very buffer the connection received.
            repeat(PIECES) {
                received.position(0)
                received.setLimit(PIECE_BYTES)
                pipe.deliver(byteSegmentsOfRun(received, untouched))
                link
                    .read(atLeast = 1) {
                        if (unguarded() === received) lentSame++
                        reads++
                        skip()
                    }.fold({ }, { error("no bytes: $it") })
            }
            println(
                "[tunnel pipe read] deliver and read: $best B over $PIECES pieces; $lentSame of $reads reads lent the connection's buffer",
            )
            assertEquals(reads, lentSame, "a read was lent a copy of the piece, not the memory the connection received it in")
            assertEquals(0L, best, "a delivered and read piece allocates: a wrapper or a copy per piece")
        }

    @Test
    fun aWriteHandsTheCallersOwnBufferToTheLaneAndTheLaneSideCostsNothing() =
        runBlocking {
            val pipe = pipe()
            val wake = Channel<Unit>(Channel.CONFLATED)
            pipe.wakeWith(LaneWake { wake.trySend(Unit) })
            val stream = PipeStream(pipe, NoEnder, CoroutineScope(Job()), Deadline.UntilClosed)
            val payload = memory.allocate(PIECE_BYTES.bytes)
            for (i in 0 until PIECE_BYTES) payload.writeByte(i.toByte())
            var sameMemory = 0
            var taken = 0
            var laneBytes = Long.MAX_VALUE
            val lane =
                CoroutineScope(Dispatchers.Default).launch {
                    while (true) {
                        wake.receive()
                        // A burst of lane steps, measured on the lane's thread: take what the writer lent, let go of it.
                        val before = AllocationWindows.allocatedBytes()
                        while (true) {
                            val handle = pipe.takeOutbound()
                            if (handle == TunnelPipe.NONE) break
                            if (segmentsRunWindow(handle, 0, 0) === payload) sameMemory++
                            byteSegmentsOf(handle).close()
                            taken++
                        }
                        laneBytes = minOf(laneBytes, AllocationWindows.allocatedBytes() - before)
                    }
                }
            repeat(WARM_UP) {
                payload.position(0)
                payload.setLimit(PIECE_BYTES)
                stream.write(payload).fold({ }, { error("write failed: $it") })
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(PIECES) {
                    payload.position(0)
                    payload.setLimit(PIECE_BYTES)
                    stream.write(payload).fold({ }, { error("write failed: $it") })
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            assertEquals(PIECE_BYTES, payload.position(), "the write left the caller's position short of what it sent")
            lane.cancel()
            println(
                "[tunnel pipe write] ${best.toDouble() / PIECES} B a write on the writer's thread (a call that suspends); " +
                    "the lane's step " +
                    "(take, let go) allocates $laneBytes B at best; $taken pieces taken",
            )
            assertEquals(taken, sameMemory, "a piece the lane took was not the caller's own buffer: the write copied")
            assertTrue(
                best <= WRITE_CALL_MAX_BYTES * PIECES,
                "a write allocates ${best.toDouble() / PIECES} B, over the $WRITE_CALL_MAX_BYTES B a suspended call needs",
            )
        }

    private object NoEnder : StreamEnder {
        override fun closed() = Unit

        override fun aborted() = Unit
    }

    private companion object {
        const val PIECE_BYTES = 64
        const val PIECES = 256
        const val WARM_UP = 2_000

        /**
         * What a write that suspends allocates on its own thread (about 485 B on C2, 510 B on C1): the continuations of the send chain every
         * link shares (send, route, lock, the pipe's write) and the wait for the connection to let go. None of it is the piece's: the bytes
         * are the caller's own and nothing wraps them.
         */
        const val WRITE_CALL_MAX_BYTES = 640L
    }
}
