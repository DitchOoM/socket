@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A frame that came in two chunks is handled from the feed's own joined copy of them. However that handler ends, the copy goes
 * back. The test is the connection's thread and the worker is a scope on virtual time, so where the handler runs is forced.
 */
class FrameFeedGivesItsCopyBackTests {
    private val scheduler = TestCoroutineScheduler()
    private val memory = CountsOut()
    private val ran = ArrayList<Int>()

    /** True while the test is the connection's thread, inside [FrameFeed.onChunk]. */
    private var onLoop = false

    private class Thrown : RuntimeException("the handler threw")

    private class CountsOut : BufferFactory by BufferFactory.managed() {
        var out = 0
            private set

        /** The largest buffer made: a frame's joined copy, where there is one. */
        var largest: PlatformBuffer? = null
            private set

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out++
            return Counted(BufferFactory.managed().allocate(size, byteOrder)).also {
                if (it.capacity > (largest?.capacity ?: 0)) largest = it
            }
        }

        /** Whether the largest buffer went back. */
        val largestIsBack: Boolean get() = (largest as? CloseableBuffer)?.isFreed == true

        private inner class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            CloseableBuffer,
            BufferWrapper {
            override var isFreed = false
                private set

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                check(!isFreed) { "given back twice" }
                isFreed = true
                out--
                inner.freeNativeMemory()
            }
        }
    }

    private object FixedClock : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun feed(
        port: TestFeedPort = TestFeedPort(onLoop = { onLoop }),
        workers: CoroutineDispatcher = StandardTestDispatcher(scheduler),
        handler: TcpFrameHandler<Tick>,
    ): FrameFeed<Tick> {
        val codec = TickCodec(WireSize.atLeast(TickCodec.HEADER.bytes), DecodeCost.Transform)
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = (1 shl 20).bytes,
            handler = handler,
            link = FakeTcpConnection().connection,
            memory = memory,
            clock = FixedClock,
            replyCap = 1024.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
            scope = CoroutineScope(workers),
        ).also { it.attach(port) }
    }

    /** A worker as fast as one can be: it runs before the connection's thread, which started it, does anything more. */
    private inner class WorkerAtOnce : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val was = onLoop
            onLoop = false
            block.run()
            onLoop = was
        }
    }

    /** A small frame and a large one arrive together: the answer to the first leaves before a worker has the second and the replies. */
    @Test
    fun theRepliesOfAPassLeaveBeforeAWorkerHasTheFrameAfterThem() {
        val order = ArrayList<String>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { _, _ ->
                order += "the socket has the replies"
                true
            })
        val codec = TickCodec()
        val feed =
            feed(port, WorkerAtOnce()) { t, reply ->
                order += "frame ${t.id}"
                if (t.payload == SMALL) reply.trySend(t, codec).orReturn { error("no reply: $it") }
            }
        val both = BufferFactory.managed().allocate((2 * TickCodec.HEADER + SMALL + LARGE).bytes)
        for ((id, payload) in listOf(1 to SMALL, 2 to LARGE)) {
            val tick =
                Tick().also {
                    it.id = id
                    it.payload = payload
                }
            codec.encode(both, tick, EncodeContext.Empty)
        }
        both.resetForRead()
        onLoop = true
        feed.onChunk(both)
        onLoop = false
        assertEquals(listOf("frame 1", "the socket has the replies", "frame 2"), order)
        feed.onEnd(End.PeerFinished)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** One frame of [payload] bytes, handed over as its first ten bytes and then the rest. */
    private fun FrameFeed<Tick>.takesInTwoChunks(payload: Int) {
        val frame = BufferFactory.managed().allocate((TickCodec.HEADER + payload).bytes)
        TickCodec().encode(
            frame,
            Tick().also {
                it.id = 1
                it.payload = payload
            },
            EncodeContext.Empty,
        )
        frame.resetForRead()
        val whole = frame.limit()
        onLoop = true
        frame.setLimit(10)
        onChunk(frame)
        frame.setLimit(whole)
        onChunk(frame)
        onLoop = false
    }

    @Test
    fun aHandlerThatThrowsOnTheConnectionsThread() {
        val feed =
            feed { t, _ ->
                ran += t.id
                throw Thrown()
            }
        feed.takesInTwoChunks(SMALL)
        assertEquals(listOf(1), ran)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    @Test
    fun aHandlerThatThrowsOnAWorker() {
        val feed =
            feed { t, _ ->
                ran += t.id
                throw Thrown()
            }
        feed.takesInTwoChunks(LARGE)
        assertEquals(emptyList(), ran, "a large frame is not the connection's thread's")
        scheduler.advanceUntilIdle()
        assertEquals(listOf(1), ran)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    @Test
    fun aConnectionThatEndsWhileAHandlerWaitsOnAWorker() {
        val feed =
            feed { t, _ ->
                ran += t.id
                awaitCancellation()
            }
        feed.takesInTwoChunks(LARGE)
        scheduler.advanceUntilIdle()
        assertEquals(listOf(1), ran, "the handler waits")
        feed.onEnd(End.PeerReset(EndCode.None))
        scheduler.advanceUntilIdle()
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** The connection's thread takes one more chunk and then the end, all while a worker is inside the handler of a frame in two chunks. */
    private fun aChunkAndThenWhileAWorkerHandlesAFrame(end: End) {
        var backInTheHandler = false
        lateinit var feed: FrameFeed<Tick>
        feed =
            feed { t, _ ->
                ran += t.id
                onLoop = true
                feed.onChunk(BufferFactory.managed().allocate(4.bytes).also { it.setLimit(4) })
                feed.onEnd(end)
                onLoop = false
                backInTheHandler = memory.largestIsBack
            }
        feed.takesInTwoChunks(LARGE)
        scheduler.advanceUntilIdle()
        assertEquals(listOf(1), ran)
        assertEquals(false, backInTheHandler, "whether the feed let go of the copy before the handler returned")
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    @Test
    fun aChunkAndTheEndWhileAWorkerHandlesAFrame() = aChunkAndThenWhileAWorkerHandlesAFrame(End.PeerFinished)

    @Test
    fun aChunkAndAResetWhileAWorkerHandlesAFrame() = aChunkAndThenWhileAWorkerHandlesAFrame(End.PeerReset(EndCode.None))

    /** The end comes before the socket is done with the replies: their buffer goes back after both. */
    private fun whileTheSocketHasTheReplies(end: End) {
        val sending = ArrayList<RepliesOut>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { _, out ->
                sending += out
                false
            })
        val feed = feed(port) { t, reply -> reply.trySend(t, TickCodec()).orReturn { error("no reply: $it") } }
        feed.takesInTwoChunks(SMALL)
        assertEquals(1, sending.size, "the replies are the socket's")
        val lent = memory.out
        feed.onEnd(end)
        scheduler.advanceUntilIdle()
        assertEquals(lent, memory.out, "buffers out until the socket is done with the replies")
        sending.single().sent()
        scheduler.advanceUntilIdle()
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    @Test
    fun theEndWhileTheSocketHasTheReplies() = whileTheSocketHasTheReplies(End.PeerFinished)

    @Test
    fun aResetWhileTheSocketHasTheReplies() = whileTheSocketHasTheReplies(End.PeerReset(EndCode.None))

    @Test
    fun aFrameHandledToItsEnd() {
        for (payload in listOf(SMALL, LARGE)) {
            val feed = feed { t, _ -> ran += t.id }
            feed.takesInTwoChunks(payload)
            scheduler.advanceUntilIdle()
            assertEquals(0, memory.out, "buffers the feed kept of $payload bytes")
            feed.onEnd(End.PeerFinished)
        }
        assertEquals(listOf(1, 1), ran)
    }

    private companion object {
        const val SMALL = 48
        const val LARGE = 64 * 1024
    }
}
