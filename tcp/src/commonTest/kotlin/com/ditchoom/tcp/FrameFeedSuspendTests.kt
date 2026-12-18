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
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ChunkUse
import com.ditchoom.transport.FrameDelivery
import com.ditchoom.transport.FrameFeed
import com.ditchoom.transport.KeptChunks
import com.ditchoom.transport.ReplyNow
import com.ditchoom.transport.TcpFrameHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
    private var pendingDone: Runnable? = null

    /** True while the test is the connection's thread, inside [FrameFeed.onChunk]. */
    private var onLoop = false

    private fun where() = if (onLoop) "loop" else "worker"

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
                delivery = FrameDelivery.Suspending(handler),
                link = wire.client,
                memory = BufferFactory.Default,
                clock = FixedClock,
                replyBytes = replyBytes.bytes,
                heldBoundNanos = Long.MAX_VALUE,
                watch = { _, _ -> },
                sent = { },
                received = { },
                failed = { failedWith = it },
                scope = CoroutineScope(StandardTestDispatcher(scheduler)),
            )
        feed.attach(
            object : ReplyNow {
                override fun sendNow(
                    bytes: PlatformBuffer,
                    done: Runnable,
                ): Boolean {
                    while (bytes.remaining() >= FRAME) {
                        bytes.readInt()
                        loopSent += bytes.readInt()
                        bytes.position(bytes.position() + FRAME - TickCodec.HEADER)
                    }
                    if (sendsComplete) return true
                    pendingDone = done
                    return false
                }
            },
            Runnable { resumed++ },
            KeptChunks { givenBack += it },
        )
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

    /** Runs the worker until [done] holds: its link writes complete on the real socket, off virtual time. */
    private suspend fun settle(done: () -> Boolean) {
        withTimeout(10.seconds) {
            while (true) {
                scheduler.advanceUntilIdle()
                if (done()) return@withTimeout
                delay(1)
            }
        }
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
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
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
                scheduler.advanceUntilIdle()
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
                assertEquals(listOf(2, 3, 4), workerSent(wire, 3), "the replies after frame 1's, in order")
                // The worker caught up: the next frame is the connection thread's again.
                assertEquals(ChunkUse.Read, feed.pass(chunk(5)))
                assertEquals("5:start:loop", ran.last())
                assertEquals(listOf(1, 5), loopSent)
                feed.onEnd(End.PeerFinished)
            } finally {
                wire.close()
            }
        }

    @Test
    fun aSendThatFindsTheQueueFullSendsTheQueueAndWaitsForTheSocketThenGoesOnOffTheLoop() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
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
                scheduler.advanceUntilIdle()
                assertEquals(listOf("1:sent:loop", "2:sent:loop"), ran, "the send waits for the socket")
                sendsComplete = true
                pendingDone!!.run()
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
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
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
                feed.onEnd(End.PeerFinished)
                settle { givenBack.size == 1 }
                assertEquals(listOf("1:start:loop", "2:start:loop", "2:cancelled:worker"), ran, "frame 3 is never handled")
                assertEquals(0, resumed, "an ended connection does not read again")
            } finally {
                wire.close()
            }
        }

    @Test
    fun aHandlerThatThrowsAfterItSuspendedEndsTheConnectionAndTheFramesAfterItAreNotHandled() =
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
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
        runTestNoTimeSkipping {
            val wire = Wire(leakedConfig())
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

    private companion object {
        const val FRAME = 16
    }
}
