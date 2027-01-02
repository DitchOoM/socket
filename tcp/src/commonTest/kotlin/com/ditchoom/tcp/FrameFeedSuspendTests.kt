@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.net.FakeNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A frame handler that suspends, with every interleaving forced, never timed: the test is the connection's thread (it calls
 * [FrameFeed.onChunk]), the worker is a scope on virtual time, and a handler suspends on a gate the test opens. What is checked:
 * the frames after a suspended one wait for it (also those of a chunk that came meanwhile), every frame and every reply keeps
 * the sender's order, the parked chunk goes back to the connection once, and reading resumes once.
 */
class FrameFeedSuspendTests {
    private val scheduler = TestCoroutineScheduler()
    private val codec = TickCodec(WireSize.exact(FRAME.bytes), DecodeCost.Parse)

    /** What happened, in order: "<id>:<step>:<loop|worker>". */
    private val ran = ArrayList<String>()

    /** The ids of the replies the connection's thread sent, in order. */
    private val loopSent = ArrayList<Int>()

    /** Chunks the feed gave back after keeping them. */
    private val givenBack = ArrayList<PlatformBuffer>()
    private var resumed = 0
    private var failedWith: Throwable? = null

    /** Whether the socket takes a send at once; when not, [pendingDone] is what the test runs to say it did. */
    private var sendsComplete = true
    private var pendingDone: RepliesOut? = null

    /** True while the test is the connection's thread, inside [FrameFeed.onChunk]. */
    private var onLoop = false

    private fun where() = if (onLoop) "loop" else "worker"

    /** The connection's side: the thread is "the loop" while [onLoop] is set; what the loop sends is read here as the peer would. */
    private val port =
        TestFeedPort(
            onLoop = { onLoop },
            send = { bytes, done ->
                while (bytes.remaining() >= FRAME) {
                    bytes.readInt()
                    loopSent += bytes.readInt()
                    bytes.position(bytes.position() + FRAME - TickCodec.HEADER)
                }
                if (sendsComplete) {
                    true
                } else {
                    pendingDone = done
                    false
                }
            },
            resumed = { resumed++ },
            givenBack = { givenBack += it },
        )

    private fun chunk(vararg ids: Int): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate((ids.size * FRAME).bytes)
        for (id in ids) codec.encode(buffer, tick(id), EncodeContext.Empty)
        buffer.resetForRead()
        return buffer
    }

    private fun tick(id: Int) =
        Tick().also {
            it.id = id
            it.payload = FRAME - TickCodec.HEADER
        }

    private fun feed(
        wire: Wire,
        replyBytes: Int = 1024,
        handler: TcpFrameHandler<Tick>,
    ): FrameFeed<Tick> {
        val feed =
            FrameFeed(
                decoder = codec,
                framing = codec,
                maxFrameBytes = (1 shl 20).bytes,
                handler = handler,
                link = wire.client.asTestConnection(),
                memory = BufferFactory.Default,
                clock = FixedClock,
                replyCap = replyBytes.bytes,
                heldBoundNanos = Long.MAX_VALUE,
                watch = { _, _ -> },
                sent = { },
                received = { },
                failed = { failedWith = it },
                scope = CoroutineScope(StandardTestDispatcher(scheduler)),
            )
        feed.attach(port)
        return feed
    }

    private fun FrameFeed<Tick>.pass(bytes: PlatformBuffer): ChunkUse {
        onLoop = true
        try {
            return onChunk(bytes)
        } finally {
            onLoop = false
        }
    }

    /** Runs the worker and the simulated network until no work is due; [done] must hold then (no time passes, none is waited for). */
    private fun settle(done: () -> Boolean) {
        scheduler.runCurrent()
        assertTrue(done(), "the worker did not get there: no work is due")
    }

    /** The ids of [count] replies the worker wrote to the link, as the peer reads them. */
    private suspend fun workerSent(
        wire: Wire,
        count: Int,
    ): List<Int> {
        val ids = ArrayList<Int>()
        withTimeout(10.seconds) {
            repeat(count) { wire.served.read(codec) { t: Tick -> ids += t.id }.orReturn { error("read: $it") } }
        }
        return ids
    }

    private object FixedClock : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    @Test
    fun aSuspendedHandlerHoldsBackTheFramesAfterItAndEveryFrameAndReplyKeepsTheSendersOrder() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val gate = CompletableDeferred<Unit>()
                val feed =
                    feed(wire) { t, reply ->
                        ran += "${t.id}:start:${where()}"
                        if (t.id == 2) {
                            gate.await()
                            // The view is still lent across the suspension: the frame's bytes were kept, not reused.
                            ran += "${t.id}:resumed:${where()}"
                        }
                        reply.send(t, codec)
                    }
                val first = chunk(1, 2, 3)
                // Frame 2 suspends: the chunk is kept (its frame 3 is read later), reading stops, frame 1's reply leaves now.
                assertEquals(ChunkUse.Kept, feed.pass(first))
                assertEquals(listOf("1:start:loop", "2:start:loop"), ran)
                assertEquals(listOf(1), loopSent)
                // A chunk that still comes is queued behind the parked frames, never run before them.
                feed.pass(chunk(4))
                scheduler.runCurrent()
                assertEquals(listOf("1:start:loop", "2:start:loop"), ran, "nothing runs while frame 2's handler waits")
                assertEquals(0, resumed)
                assertTrue(givenBack.isEmpty())

                gate.complete(Unit)
                settle { resumed == 1 }
                assertEquals(
                    listOf("1:start:loop", "2:start:loop", "2:resumed:worker", "3:start:worker", "4:start:worker"),
                    ran,
                )
                assertEquals(1, givenBack.size, "the kept chunk goes back once")
                assertSame(first, givenBack.single())
                val workerIds = workerSent(wire, 3)
                assertEquals(listOf(2, 3, 4), workerIds, "the replies after frame 1's, in order")
                // The worker caught up: the next frame is the connection thread's again.
                assertEquals(ChunkUse.Read, feed.pass(chunk(5)))
                assertEquals("5:start:loop", ran.last())
                assertEquals(listOf(1, 5), loopSent)
                // Loop (frame 1), then the worker (2 to 4), then the loop again (5): one order, the sender's.
                assertEquals(listOf(1, 2, 3, 4, 5), loopSent.take(1) + workerIds + loopSent.drop(1))
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aSendThatFindsTheQueueFullSendsTheQueueAndWaitsForTheSocketThenGoesOnOffTheLoop() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                sendsComplete = false
                // Room for two replies a pass.
                val feed =
                    feed(wire, replyBytes = 2 * FRAME) { t, reply ->
                        reply.send(t, codec)
                        ran += "${t.id}:sent:${where()}"
                    }
                assertEquals(ChunkUse.Kept, feed.pass(chunk(1, 2, 3, 4)))
                // Frame 3's send found the queue full: it sent 1 and 2 (the socket has not taken them yet) and waits.
                assertEquals(listOf("1:sent:loop", "2:sent:loop"), ran)
                assertEquals(listOf(1, 2), loopSent)
                scheduler.runCurrent()
                assertEquals(listOf("1:sent:loop", "2:sent:loop"), ran, "the send waits for the socket")
                sendsComplete = true
                pendingDone!!.sent()
                settle { resumed == 1 }
                assertEquals(listOf("1:sent:loop", "2:sent:loop", "3:sent:worker", "4:sent:worker"), ran)
                assertEquals(listOf(3, 4), workerSent(wire, 2))
                assertEquals(1, givenBack.size)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aConnectionThatEndsWhileAHandlerWaitsCancelsItAndGivesTheKeptChunkBack() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val never = CompletableDeferred<Unit>()
                val feed =
                    feed(wire) { t, _ ->
                        ran += "${t.id}:start:${where()}"
                        if (t.id == 2) {
                            try {
                                never.await()
                            } catch (cancelled: CancellationException) {
                                ran += "${t.id}:cancelled:${where()}"
                                throw cancelled
                            }
                        }
                    }
                assertEquals(ChunkUse.Kept, feed.pass(chunk(1, 2, 3)))
                feed.onEnd(End.PeerReset(EndCode.None))
                settle { givenBack.size == 1 }
                assertEquals(listOf("1:start:loop", "2:start:loop", "2:cancelled:worker"), ran, "frame 3 is never handled")
                assertEquals(0, resumed, "an ended connection does not read again")
            } finally {
                wire.close()
            }
        }

    @Test
    fun aHandlerThatThrowsAfterItSuspendedEndsTheConnectionAndTheFramesAfterItAreNotHandled() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val gate = CompletableDeferred<Unit>()
                val feed =
                    feed(wire) { t, _ ->
                        ran += "${t.id}:start:${where()}"
                        if (t.id == 2) {
                            gate.await()
                            throw IllegalStateException("handler failed")
                        }
                    }
                assertEquals(ChunkUse.Kept, feed.pass(chunk(1, 2, 3)))
                gate.complete(Unit)
                settle { givenBack.size == 1 }
                assertEquals("handler failed", failedWith?.message)
                assertEquals(listOf("1:start:loop", "2:start:loop"), ran)
                assertEquals(0, resumed)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aHandlerThatSuspendsOnAFrameJoinedFromTwoChunksParksTheFeedsOwnCopyAndKeepsNoChunk() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val gate = CompletableDeferred<Unit>()
                val feed =
                    feed(wire) { t, _ ->
                        ran += "${t.id}:start:${where()}"
                        if (t.id == 7) {
                            gate.await()
                            ran += "${t.id}:resumed:${where()}"
                        }
                    }
                val both = chunk(7, 8)
                val total = both.limit()
                both.setLimit(10)
                assertEquals(ChunkUse.Read, feed.pass(both))
                both.setLimit(total)
                // The joined carry holds frame 7 and 8: the feed's own memory, so the connection's chunk is not kept.
                assertEquals(ChunkUse.Pause, feed.pass(both))
                assertEquals(listOf("7:start:loop"), ran)
                gate.complete(Unit)
                settle { resumed == 1 }
                assertEquals(listOf("7:start:loop", "7:resumed:worker", "8:start:worker"), ran)
                assertTrue(givenBack.isEmpty())
                assertEquals(ChunkUse.Read, feed.pass(chunk(9)))
                assertEquals("9:start:loop", ran.last())
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    /** The loop's turn: runs what the feed posted to the connection's thread, with the test as that thread, until nothing is posted. */
    private fun runPosted() {
        onLoop = true
        try {
            while (port.posted.isNotEmpty()) port.posted.removeAt(0).run()
        } finally {
            onLoop = false
        }
    }

    private fun settleLoop(done: () -> Boolean) {
        // The loop's turns and the worker's feed each other: run both until neither has anything left.
        do {
            runPosted()
            scheduler.runCurrent()
        } while (port.posted.isNotEmpty())
        assertTrue(done(), "the loop and the worker did not get there: no work is due")
    }

    private fun bigBuffer(size: Int): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate(size.bytes)
        repeat(size / 4) { buffer.writeInt(it) }
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun aHandlerResumedFromTheLoopsOwnThreadContinuesThereAndOneResumedFromAnyOtherThreadContinuesOnAWorker() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val fromLoop = CompletableDeferred<Unit>()
                val fromElsewhere = CompletableDeferred<Unit>()
                val feed =
                    feed(wire) { t, _ ->
                        ran += "${t.id}:start:${where()}"
                        when (t.id) {
                            2 -> {
                                fromLoop.await()
                                ran += "${t.id}:resumed:${where()}"
                            }
                            5 -> {
                                fromElsewhere.await()
                                ran += "${t.id}:resumed:${where()}"
                            }
                        }
                    }
                assertEquals(ChunkUse.Kept, feed.pass(chunk(1, 2, 3)))
                // The awaited operation completes on the connection's own thread (our own I/O, a timer, another link on its loop).
                onLoop = true
                fromLoop.complete(Unit)
                onLoop = false
                assertEquals(1, port.posted.size, "the resumption is a turn of the loop's, not a call inside the completer")
                assertEquals(listOf("1:start:loop", "2:start:loop"), ran)
                settleLoop { resumed == 1 }
                assertEquals(listOf("1:start:loop", "2:start:loop", "2:resumed:loop", "3:start:loop"), ran)
                assertEquals(1, givenBack.size)

                // The next one's operation completes anywhere else: a worker continues it, and nothing is posted to the loop.
                assertEquals(ChunkUse.Kept, feed.pass(chunk(4, 5, 6)))
                fromElsewhere.complete(Unit)
                assertTrue(port.posted.isEmpty())
                settle { resumed == 2 }
                assertEquals(
                    listOf("4:start:loop", "5:start:loop", "5:resumed:worker", "6:start:worker"),
                    ran.drop(4),
                )
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aLargeReplyIsWrittenFromWhereItIsInOneGatherBehindTheSmallOnesQueuedBeforeIt() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val big = bigBuffer(8_192)
                val feed =
                    feed(wire, replyBytes = 16_384) { t, reply ->
                        if (t.id < 3) reply.send(t, codec) else reply.send(big)
                    }
                // Two small replies are queued; the third is large: queued ones and large leave in one write, nothing copied.
                assertEquals(ChunkUse.Read, feed.pass(chunk(1, 2, 3)))
                assertEquals(1, port.writes.size)
                assertEquals(2 * FRAME, port.writes.single().first, "the queued replies lead the gather")
                assertSame(big, port.writes.single().second, "the caller's own bytes are written from where they are")
                assertEquals(8_192, big.remaining(), "the bytes were not copied or consumed by the feed")
                assertTrue(loopSent.isEmpty(), "the queue went in the gather, not as a send of its own")
                // The queue is the connection's again: the next pass replies as before.
                assertEquals(ChunkUse.Read, feed.pass(chunk(1)))
                assertEquals(listOf(1), loopSent)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aLargeReplyWaitsBehindWhatTheSocketStillHasOfTheQueueAndThenLeavesAlone() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val big = bigBuffer(8_192)
                sendsComplete = false
                val feed =
                    feed(wire, replyBytes = 16_384) { t, reply ->
                        if (t.id == 1) reply.send(t, codec) else reply.send(big)
                    }
                assertEquals(ChunkUse.Read, feed.pass(chunk(1)))
                assertEquals(listOf(1), loopSent, "the socket took part of the first reply and has the rest")
                // The next reply is large: it may not overtake what the socket still has, so it waits, and the connection stops reading.
                assertEquals(ChunkUse.Kept, feed.pass(chunk(2)))
                scheduler.runCurrent()
                assertTrue(port.writes.isEmpty(), "nothing leaves while the socket has the earlier bytes")
                sendsComplete = true
                pendingDone!!.sent()
                settle { resumed == 1 }
                assertEquals(1, port.writes.size)
                assertEquals(-1, port.writes.single().first, "nothing was queued: the large reply is alone")
                assertSame(big, port.writes.single().second)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun theReplyBufferGrowsWithWhatTheRepliesNeedAndShrinksWhenTheyNoLongerDoAndABigReplyLeavesItAlone() =
        runTest(StandardTestDispatcher(scheduler)) {
            val wire = Wire(leakedConfig(), VirtualWire(FakeNetwork(this), this))
            wire.open()
            try {
                val feed =
                    feed(wire, replyBytes = 64 * 1024) { t, reply ->
                        when (t.id) {
                            1 -> reply.trySend(t, codec)
                            2 -> reply.send(3_000.bytes) { out -> repeat(750) { out.writeInt(it) } }
                            3 -> reply.send(100_000.bytes) { out -> repeat(25_000) { out.writeInt(it) } }
                            4 -> {
                                reply.send(600.bytes) { out -> repeat(150) { out.writeInt(it) } }
                                reply.send(600.bytes) { out -> repeat(150) { out.writeInt(it) } }
                            }
                        }
                    }
                assertEquals(0, feed.replyBufferBytes, "no reply, no buffer")
                feed.pass(chunk(1))
                assertEquals(1_024, feed.replyBufferBytes, "it starts small")
                // A reply of 3,000 bytes does not fit: the buffer is made again, big enough, with nothing to copy.
                feed.pass(chunk(2))
                assertEquals(4_096, feed.replyBufferBytes)
                // A reply past the cap leaves from memory of its own: the buffer stays what it was.
                feed.pass(chunk(3))
                assertEquals(1, port.writes.size)
                assertEquals(
                    100_000,
                    port.writes
                        .single()
                        .second
                        .remaining(),
                )
                assertEquals(4_096, feed.replyBufferBytes)
                // Many small passes: it shrinks, a step at a time.
                repeat(600) { feed.pass(chunk(1)) }
                feed.pass(chunk(1))
                assertEquals(1_024, feed.replyBufferBytes)
                // Two replies that do not fit together: the second waited for the first to leave, and the next buffer is bigger.
                feed.pass(chunk(4))
                assertEquals(2_048, feed.replyBufferBytes)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    private companion object {
        const val FRAME = 16
    }
}
