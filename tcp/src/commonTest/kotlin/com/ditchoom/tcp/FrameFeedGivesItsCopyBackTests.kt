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
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out++
            return Counted(BufferFactory.managed().allocate(size, byteOrder))
        }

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

    private fun feed(handler: TcpFrameHandler<Tick>): FrameFeed<Tick> {
        val codec = TickCodec(WireSize.atLeast(TickCodec.HEADER.bytes), DecodeCost.Transform)
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = (1 shl 20).bytes,
            handler = handler,
            link = FakeTcpConnection(),
            memory = memory,
            clock = FixedClock,
            replyCap = 1024.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
            scope = CoroutineScope(StandardTestDispatcher(scheduler)),
        ).also { it.attach(TestFeedPort(onLoop = { onLoop })) }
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
        feed.onEnd(End.PeerFinished)
        scheduler.advanceUntilIdle()
        assertEquals(0, memory.out, "buffers the feed kept")
    }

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
