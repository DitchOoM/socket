package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A receiver that blocks in [QuicStreamReceiver.onBytes] holds back its own stream's peer, through the stream's shut
 * flow-control window, with bounded memory, and slows only its own connection's handler lane: a neighbour connection's
 * upload on the same server finishes while it blocks. Counted, not timed: what the slow stream's peer got to queue
 * against what its receiver was given.
 */
class ReceiverBackpressureTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * One server-side receiver: takes at most [part] bytes of each call, checking each is the next of the pattern the
     * client wrote, and blocks [blockMs] in each call. What it leaves is offered again.
     */
    private class Upload(
        private val delivered: AtomicLong,
        private val calls: AtomicLong,
        private val blockMs: Long,
        private val part: Int,
        private val outOfOrder: AtomicLong,
    ) : QuicStreamReceiver {
        val end = CompletableDeferred<End>()

        override fun onBytes(bytes: ReadBuffer) {
            calls.incrementAndGet()
            val taking = minOf(part, bytes.remaining())
            repeat(taking) {
                val at = delivered.getAndIncrement()
                if (bytes.readByte() != (at % PATTERN).toByte()) outOfOrder.incrementAndGet()
            }
            if (blockMs > 0) Thread.sleep(blockMs)
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }
    }

    @Test
    fun aReceiverThatBlocksHoldsBackOnlyItsOwnStreamsPeer() =
        recordedBlocking {
            skipOnMissingNativeLib(ReceiverBackpressureTests::class) {
                val slowDelivered = AtomicLong()
                val slowCalls = AtomicLong()
                val fastDelivered = AtomicLong()
                val fastCalls = AtomicLong()
                val outOfOrder = AtomicLong()
                // Told once the server's handler has read the marker of its stream: whatever is written before is read with it.
                val markerRead = mapOf(SLOW to CompletableDeferred<Unit>(), FAST to CompletableDeferred<Unit>())
                withCoreServer(realClock, onConnection = { core ->
                    core.public().acceptEachStream {
                        val stream = this as QuicStream
                        // The first byte names the stream's receiver: S blocks in every call, anything else does not.
                        // The first byte names the receiver; it is read alone, so the pattern starts with the next.
                        val first =
                            stream.receive.seam
                                .read { it.readByte() }
                                .getOrElse { return@acceptEachStream }
                        markerRead.getValue(first).complete(Unit)
                        val upload =
                            if (first == SLOW) {
                                Upload(slowDelivered, slowCalls, BLOCK_MS, SLOW_PART, outOfOrder)
                            } else {
                                Upload(fastDelivered, fastCalls, 0, Int.MAX_VALUE, outOfOrder)
                            }
                        stream.receive.receive(upload)
                        upload.end.await()
                    }
                }) { server ->
                    val slow = connectCore(realClock, server.port, loops = loops, factory = leakedMemory()).connection.public()
                    val fast = connectCore(realClock, server.port, loops = loops, factory = leakedMemory()).connection.public()
                    val slowStream = slow.open().getOrElse { fail("not opened: $it") }
                    val fastStream = fast.open().getOrElse { fail("not opened: $it") }
                    val slowQueued = AtomicLong()
                    val chunk = BufferFactory.Default.allocate(CHUNK.bytes)
                    val slowWriter =
                        launch(Dispatchers.Default) {
                            slowStream.send.seam.write(byteOf(SLOW))
                            markerRead.getValue(SLOW).await()
                            val mine = BufferFactory.Default.allocate(CHUNK.bytes)
                            while (slowQueued.get() < SLOW_TOTAL) {
                                pattern(mine, slowQueued.get())
                                if (slowStream.send.seam.write(mine) !== StreamWrite.Written) return@launch
                                slowQueued.addAndGet(CHUNK.toLong())
                            }
                        }
                    // The neighbour uploads everything while the slow receiver blocks in its calls.
                    fastStream.send.seam.write(byteOf(FAST))
                    withTimeout(WAIT) { markerRead.getValue(FAST).await() }
                    var sent = 0L
                    while (sent < FAST_TOTAL) {
                        pattern(chunk, sent)
                        if (fastStream.send.seam.write(chunk) !== StreamWrite.Written) fail("the neighbour's write failed")
                        sent += CHUNK
                    }
                    fastStream.send.closeWrite()
                    withTimeout(WAIT) { while (fastDelivered.get() < FAST_TOTAL) kotlinx.coroutines.delay(5) }
                    val queued = slowQueued.get()
                    val given = slowDelivered.get()
                    println(
                        "[receiver backpressure] neighbour: %d B in %d calls, done; slow: peer queued %d B, receiver given %d B in %d calls (%d ms each), held back %d B"
                            .format(fastDelivered.get(), fastCalls.get(), queued, given, slowCalls.get(), BLOCK_MS, queued - given),
                    )
                    // What the slow receiver left in each call is offered again: its calls go on, each taking the next part.
                    withTimeout(WAIT) { while (slowCalls.get() < REOFFERS) kotlinx.coroutines.delay(5) }
                    slowWriter.cancel()
                    assertTrue(outOfOrder.get() == 0L, "every byte a receiver took was the next: ${outOfOrder.get()} out of order")
                    // A call takes at most its part of what it is offered, which can be less than a part.
                    assertTrue(slowDelivered.get() > SLOW_PART, "what the first call left was offered again: ${slowDelivered.get()} B")
                    assertTrue(queued < SLOW_TOTAL, "the slow stream's peer was held back: it queued $queued of $SLOW_TOTAL")
                    assertTrue(
                        queued - given <= HELD_BOUND,
                        "what waits for the slow receiver is bounded by its window and buffers: ${queued - given} B (bound $HELD_BOUND)",
                    )
                    slow.close()
                    fast.close()
                }
            }
        }

    private companion object {
        const val SLOW: Byte = 'S'.code.toByte()
        const val FAST: Byte = 'F'.code.toByte()
        const val BLOCK_MS = 50L
        const val PATTERN = 251

        /** The slow receiver takes this much of each call and leaves the rest. */
        const val SLOW_PART = 4_096
        const val REOFFERS = 5L
        const val CHUNK = 16_384
        const val SLOW_TOTAL = 64L * 1_048_576
        const val FAST_TOTAL = 8L * 1_048_576

        /**
         * The stream's receive window can grow to twice its initial 1 MiB while the receiver drains it, plus the sender's
         * 64 KiB queue, the receiver's 64 KiB lent buffer and a write in flight.
         */
        const val HELD_BOUND = 2L * 1_048_576 + 3L * 65_536
        val WAIT = 60.seconds

        /** Fills [buffer] with the pattern from [offset]: byte i of the stream is i mod [PATTERN]. */
        fun pattern(
            buffer: com.ditchoom.buffer.PlatformBuffer,
            offset: Long,
        ) {
            buffer.resetForWrite()
            repeat(CHUNK) { buffer.writeByte(((offset + it) % PATTERN).toByte()) }
            buffer.resetForRead()
        }

        fun byteOf(value: Byte) =
            BufferFactory.Default.allocate(1.bytes).apply {
                writeByte(value)
                resetForRead()
            }
    }
}
