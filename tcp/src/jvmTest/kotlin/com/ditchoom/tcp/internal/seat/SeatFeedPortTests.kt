@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.HeldOver
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.tcp.FeedPort
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.HandClock
import com.ditchoom.tcp.RepliesOut
import com.ditchoom.tcp.TcpEngine
import com.ditchoom.tcp.TcpFrameHandler
import com.ditchoom.tcp.TcpReply
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A receiver's side of a real seat: how long replies wait for a peer that reads nothing, and what becomes of a handler as the loop stops.
 * The limits are read on a clock the test moves; the 10 s bounds only stop a hang from hanging the suite.
 */
class SeatFeedPortTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val open = ArrayList<AutoCloseable>().apply { add(listener) }
    private val clock = HandClock()

    @AfterTest
    fun closeAll() = open.asReversed().forEach { it.close() }

    /** A socket that takes [takes] bytes and then none: its peer reads nothing and its buffers are full. */
    private class Full(
        inner: SeatChannel,
        takes: Int,
    ) : SeatChannel by inner {
        private val room = AtomicInteger(takes)

        /** The loop would find the real socket ready at once, again and again. */
        override val pauseBeforeWrite: Duration get() = 1.hours

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            val first = sources[0] ?: return 0L
            val taken = minOf(room.getAndSet(0), first.remaining())
            first.position(first.position() + taken)
            return taken.toLong()
        }
    }

    private class Link(
        override val linkSeat: TcpSeat,
        override val linkClock: Clock,
        policy: Deadline,
    ) : TcpEngine by FakeTcpConnection(Deadline.UntilClosed, policy),
        SeatedLink {
        override fun takesInPlace(buffer: ReadBuffer): Boolean = true
    }

    private fun nio(): SeatChannel {
        val ours = SocketChannel.open(listener.localAddress).also { open += it }
        open += listener.accept()
        ours.configureBlocking(false)
        return NioSeatChannel(ours)
    }

    private fun full(
        takes: Int,
        policy: Deadline,
    ): FeedPort {
        val seat = TcpSeat(Full(nio(), takes), TcpSeat.loops.next { throw it }, CountingChunks())
        open += AutoCloseable { seat.abort() }
        return SeatFeedPort(Link(seat, clock, policy))
    }

    private fun some(count: Int): PlatformBuffer {
        val bytes = BufferFactory.Default.allocate(count.bytes)
        bytes.position(count)
        bytes.resetForRead()
        return bytes
    }

    private class Told : RepliesOut {
        val how = CompletableDeferred<Outcome<Unit, Failure>>()

        override fun sent() {
            check(how.complete(Outcome.Ok)) { "told twice" }
        }

        override fun notSent(why: Failure) {
            check(how.complete(Outcome.failed(why))) { "told twice" }
        }
    }

    // ---- how long replies wait ----

    private fun aPassesRepliesWaitAsLongAsTheWritePolicySays(takes: Int): Unit =
        runBlocking(Dispatchers.Default) {
            val port = full(takes, Deadline.Within(LIMIT))
            val told = Told()
            assertEquals(false, port.sendNow(some(1_000), told))
            assertEquals(LIMIT.inWholeNanoseconds, withTimeout(10.seconds) { clock.sleeps.receive() }.raw, "the limit armed")
            assertEquals(false, told.how.isCompleted, "told before the limit")
            clock.advance(LIMIT)
            assertIs<DeadlinePassed>(withTimeout(10.seconds) { told.how.await() }.fold({ it }, { it }))
        }

    @Test
    fun aPassesRepliesWaitAsLongAsTheWritePolicySays() = aPassesRepliesWaitAsLongAsTheWritePolicySays(takes = 0)

    @Test
    fun aPassesRepliesOfWhichAPartWentWaitAsLongAsTheWritePolicySays() = aPassesRepliesWaitAsLongAsTheWritePolicySays(takes = 10)

    private fun aBigReplyWaitsAsLongAsTheWritePolicySays(queued: PlatformBuffer?): Unit =
        runBlocking(Dispatchers.Default) {
            val port = full(takes = 10, Deadline.Within(LIMIT))
            val writing = async { port.write(queued, some(100_000)) }
            assertEquals(LIMIT.inWholeNanoseconds, withTimeout(10.seconds) { clock.sleeps.receive() }.raw, "the limit armed")
            assertEquals(false, writing.isCompleted, "answered before the limit")
            clock.advance(LIMIT)
            assertIs<DeadlinePassed>(withTimeout(10.seconds) { writing.await() }.fold({ it }, { it }))
        }

    @Test
    fun aBigReplyWaitsAsLongAsTheWritePolicySays() = aBigReplyWaitsAsLongAsTheWritePolicySays(null)

    @Test
    fun aBigReplyBehindOthersWaitsAsLongAsTheWritePolicySays() = aBigReplyWaitsAsLongAsTheWritePolicySays(some(100))

    /** What the socket takes at once arms nothing. */
    @Test
    fun repliesTheSocketTakesArmNoLimit() {
        val port = full(takes = 1_000, Deadline.Within(LIMIT))
        assertEquals(true, port.sendNow(some(1_000), Told()))
        assertEquals(true, clock.sleeps.tryReceive().isFailure, "whether a limit was armed")
    }

    // ---- the loop stops ----

    private fun ChannelLoop.stopWith(cause: Throwable) =
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop): Unit = throw cause

                override fun gone(end: LoopStopped) = Unit
            },
        )

    private enum class Seen { TheEnd, Nothing }

    /**
     * A handler with [CHILDREN] children, started in the pass; the first of them stops the loop, so the turns after the first find it gone.
     * Whoever waits must go on all the same: every child is over, the handler too, and the chunk it was lent is back.
     */
    private fun theLoopStopsWithTurnsStillWaiting(feedSees: Seen) {
        val loop = ChannelLoop("stops").also { it.start() }
        val chunks = CountingChunks()
        val seat = TcpSeat(nio(), loop, chunks)
        val port = SeatFeedPort(Link(seat, clock, Deadline.UntilClosed))
        val childrenOver = AtomicInteger()
        val ran = AtomicInteger()
        val handlerOver = CompletableDeferred<Unit>()
        val codec = TickCodec()
        val feed =
            FrameFeed(
                decoder = codec,
                framing = codec,
                maxFrameBytes = 1024.bytes,
                handler =
                    object : TcpFrameHandler<Tick> {
                        override suspend fun onFrame(
                            value: Tick,
                            reply: TcpReply,
                        ) = try {
                            coroutineScope {
                                repeat(CHILDREN) {
                                    launch {
                                        if (ran.incrementAndGet() == 1) loop.stopWith(IllegalStateException("stopped by the test"))
                                    }.invokeOnCompletion { childrenOver.incrementAndGet() }.let { }
                                }
                            }
                        } finally {
                            handlerOver.complete(Unit).let { }
                        }
                    },
                link = FakeTcpConnection().connection,
                memory = BufferFactory.managed(),
                clock = clock,
                replyCap = 1024.bytes,
                heldBoundNanos = Long.MAX_VALUE,
                watch = { _, _ -> },
                sent = { },
                received = { },
                failed = { },
            ).also { it.attach(port) }
        val installed = seat.push(feed, HeldOver.Nothing) { if (feedSees == Seen.TheEnd) feed.onEnd(End.WeClosed(EndCode.None)) }
        assertEquals<PushInstall>(PushInstall.Installed, installed)
        val frame = BufferFactory.managed().allocate(TickCodec.HEADER.bytes)
        codec.encode(frame, Tick().also { it.id = 1 }, EncodeContext.Empty)
        frame.resetForRead()
        (open.last() as SocketChannel).write(java.nio.ByteBuffer.wrap(ByteArray(TickCodec.HEADER) { frame.readByte() }))
        runBlocking { withTimeout(10.seconds) { handlerOver.await() } }
        assertEquals(CHILDREN, childrenOver.get(), "children that are over")
        if (feedSees == Seen.Nothing) assertEquals(CHILDREN, ran.get(), "children that ran")
        runBlocking { withTimeout(10.seconds) { while (chunks.given.any { it.freeCount == 0 }) kotlinx.coroutines.yield() } }
        assertEquals(true, chunks.given.all { it.freeCount == 1 }, "chunks given back once")
    }

    @Test
    fun theLoopStopsWithTurnsStillWaiting() = theLoopStopsWithTurnsStillWaiting(Seen.Nothing)

    @Test
    fun theLoopStopsWithTurnsStillWaitingAndTheFeedIsTold() = theLoopStopsWithTurnsStillWaiting(Seen.TheEnd)

    private companion object {
        val LIMIT = 5.seconds
        const val CHILDREN = 1_000
    }
}
