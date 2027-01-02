@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.tcp.FrameFeed
import com.ditchoom.tcp.TcpFrameHandler
import com.ditchoom.tcp.TcpReply
import com.ditchoom.tcp.TestFeedPort
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration

/**
 * What a connection's reads hold when a receiver takes their place, over the real reads, the real [SeatReader] and the real [FrameFeed]: the
 * test is the loop and every other thread, so each order is forced. Every buffer is given back once.
 */
class HeldOverTest {
    /** The socket: what [arrives] is read one piece at a time. */
    private class Wire : ChannelRead {
        private val pieces = ArrayDeque<PlatformBuffer>()

        fun arrives(piece: PlatformBuffer) = pieces.addLast(piece)

        override fun read(into: PlatformBuffer): Int {
            val next = pieces.removeFirstOrNull() ?: return 0
            val count = next.remaining()
            into.write(next)
            return count
        }
    }

    /** Buffers out now. A second give-back, or one of another's buffer, is an error. */
    private class Pool : ChunkSource {
        val out = ArrayList<PlatformBuffer>()

        override fun take(): PlatformBuffer = BufferFactory.Default.allocate(CHUNK.bytes).also { out += it }

        override fun giveBack(buffer: PlatformBuffer) {
            val at = out.indexOfFirst { it === buffer }
            check(at >= 0) { "given back twice, or not one of these" }
            out.removeAt(at).let { }
        }
    }

    private object Still : Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private val wire = Wire()
    private val pool = Pool()
    private val reader = SeatReader(wire, pool, { })
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + steps)
    private val codec = TickCodec()
    private var receivedByTheReads = 0
    private var receivedByTheFeed = 0

    private inner class Source : ChunkReads {
        override fun now(): Any = reader.look { EndOfStream() }

        override suspend fun next(deadline: Duration): Any = reader.read { EndOfStream() }

        override fun giveBack(bytes: ReadBuffer) = pool.giveBack(bytes as PlatformBuffer)
    }

    private val reads =
        object : ChunkedReads(Source(), clock = Still) {
            override fun counted(bytes: ReadBuffer) {
                receivedByTheReads += bytes.remaining()
            }
        }

    private val seen = ArrayList<Int>()
    private val ends = ArrayList<End>()

    /** The handler of the frame [waitsAt] waits for this. */
    private val goOn = CompletableDeferred<Unit>()

    private fun feed(waitsAt: Int = 0): FrameFeed<Tick> =
        FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = CHUNK.bytes,
            handler =
                object : TcpFrameHandler<Tick> {
                    override suspend fun onFrame(
                        value: Tick,
                        reply: TcpReply,
                    ) {
                        val id = value.id
                        if (id == waitsAt) goOn.await()
                        seen += id
                    }

                    override fun onEnd(end: End) {
                        ends += end
                    }
                },
            link = FakeTcpConnection().connection,
            memory = BufferFactory.Default,
            clock = Still,
            replyCap = 64.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { receivedByTheFeed += it.remaining() },
            failed = { throw it },
            scope = scope,
        ).also { it.attach(TestFeedPort(givenBack = pool::giveBack)) }

    private fun frames(ids: IntRange): PlatformBuffer {
        val all = BufferFactory.Default.allocate((ids.count() * FRAME).bytes)
        for (id in ids) {
            val tick =
                Tick().also {
                    it.id = id
                    it.payload = FRAME - TickCodec.HEADER
                }
            codec.encode(all, tick, EncodeContext.Empty)
        }
        all.resetForRead()
        return all
    }

    /** A read takes what is there and leaves all but the first [bytes] of it. */
    private fun aReadTakes(bytes: Int) {
        assertSame<Any>(reads, reads.takeNow(1))
        with(reads.lent) { skip(bytes) }
        reads.readDone()
    }

    private fun receive(feed: FrameFeed<Tick>): PushInstall =
        reads.handOver({ PushInstall.Busy }, { error("ended $it") }) { given ->
            val held = given.take()
            val put =
                reader.push(feed, held) { state ->
                    feed.onEnd(if (state === ReadState.Finished) End.PeerFinished else End.WeClosed(EndCode.None))
                }
            if (put !== PushInstall.Installed) given.putBack(held)
            put
        }

    private fun assertSeen(ids: IntRange) = assertEquals(ids.toList(), seen)

    private fun assertAllGivenBack() = assertEquals(0, pool.out.size, "buffers still out")

    @Test
    fun whatTheReadsHoldComesBeforeWhatTheSocketHasAndIsCountedOnce() {
        wire.arrives(frames(1..5))
        aReadTakes(FRAME)
        wire.arrives(frames(6..7))
        assertSame(PushInstall.Installed, receive(feed()))
        assertEquals(true, reader.startPush())
        assertSeen(2..5)
        assertEquals(true, reader.readable())
        assertSeen(2..7)
        assertEquals(5 * FRAME, receivedByTheReads)
        assertEquals(2 * FRAME, receivedByTheFeed)
        assertAllGivenBack()
    }

    /** The socket turns readable before the receiver's own start ran. */
    @Test
    fun aSocketThatIsReadableFirstDoesNotPassWhatTheReadsHold() {
        wire.arrives(frames(1..3))
        aReadTakes(FRAME)
        wire.arrives(frames(4..5))
        assertSame(PushInstall.Installed, receive(feed()))
        assertEquals(true, reader.readable())
        assertSeen(2..5)
        assertEquals(true, reader.startPush())
        assertSeen(2..5)
        assertAllGivenBack()
    }

    /** A read gave up in the middle of a frame, and the loop read on for it: held bytes, bytes read ahead, and the socket's, in that order. */
    @Test
    fun whatTheReadsHoldComesBeforeWhatWasReadAhead() {
        val sent = frames(1..4)
        sent.setLimit(FRAME + 5)
        wire.arrives(sent)
        aReadTakes(FRAME)
        val waits = scope.async { reader.read { EndOfStream() } }.also { steps.runAll() }
        waits.cancel()
        steps.runAll()
        val ahead = frames(1..4)
        ahead.position(FRAME + 5)
        ahead.setLimit(3 * FRAME)
        wire.arrives(ahead)
        reader.readable().let { }
        val last = frames(1..4)
        last.position(3 * FRAME)
        wire.arrives(last)
        assertSame(PushInstall.Installed, receive(feed()))
        assertEquals(true, reader.readable())
        assertSeen(2..4)
        assertAllGivenBack()
    }

    /** The handler reads the held bytes where they lie for as long as it waits: they go back when it is done, and not before. */
    @Test
    fun aHandlerThatWaitsKeepsWhatTheReadsHeldUntilItReturns() {
        wire.arrives(frames(1..4))
        aReadTakes(FRAME)
        assertSame(PushInstall.Installed, receive(feed(waitsAt = 2)))
        assertEquals(false, reader.startPush())
        assertEquals(1, pool.out.size)
        assertEquals(emptyList(), seen)
        goOn.complete(Unit)
        steps.runAll()
        assertSeen(2..4)
        assertAllGivenBack()
    }

    /** A block that used nothing and one more piece: the reads hold a buffer of their own, not the socket's. */
    @Test
    fun piecesTheReadsJoinedReachTheReceiverToo() {
        val sent = frames(1..3)
        sent.setLimit(5)
        wire.arrives(sent)
        aReadTakes(0)
        val rest = frames(1..3)
        rest.position(5)
        wire.arrives(rest)
        assertSame<Any>(reads, reads.takeNow(3 * FRAME))
        with(reads.lent) { skip(FRAME) }
        reads.readDone()
        assertSame(PushInstall.Installed, receive(feed()))
        assertEquals(true, reader.startPush())
        assertSeen(2..3)
        assertAllGivenBack()
    }

    /** The look a half-close takes at the link holds what it finds for the next read: with no read at all it is the receiver's. */
    @Test
    fun whatAHalfClosesLookFoundReachesTheReceiver() {
        wire.arrives(frames(1..2))
        reads.lookForLoss().let { }
        assertSame(PushInstall.Installed, receive(feed()))
        assertEquals(true, reader.startPush())
        assertSeen(1..2)
        assertAllGivenBack()
    }

    /** A write learns that the sender has finished, on its own thread, before the loop came to start the receiver. */
    @Test
    fun theSendersEndIsToldBehindWhatTheReadsHeldAlsoWhenItIsKnownBefore() {
        wire.arrives(frames(1..3))
        aReadTakes(FRAME)
        assertSame(PushInstall.Installed, receive(feed()))
        reader.ended(StreamEnd.Known.PeerFinished)
        assertEquals(emptyList(), ends)
        reader.startPush().let { }
        steps.runAll()
        assertSeen(2..3)
        assertEquals(listOf<End>(End.PeerFinished), ends)
        assertAllGivenBack()
    }

    /** That the connection broke is told at once: what the reads held goes back unread, as every frame behind a reset does. */
    @Test
    fun aBreakIsToldBeforeTheReceiverBegan() {
        wire.arrives(frames(1..3))
        aReadTakes(FRAME)
        assertSame(PushInstall.Installed, receive(feed()))
        reader.fail(EndOfStream())
        assertIs<End.WeClosed>(ends.single())
        reader.startPush().let { }
        assertEquals(emptyList(), seen)
        assertAllGivenBack()
    }

    @Test
    fun aReceiverThatEndsBeforeItBeganGivesBackWhatTheReadsHeld() {
        wire.arrives(frames(1..2))
        aReadTakes(FRAME)
        val feed = feed()
        assertSame(PushInstall.Installed, receive(feed))
        feed.onEnd(End.WeClosed(EndCode.None))
        assertAllGivenBack()
        reader.startPush().let { }
        assertEquals(emptyList(), seen)
    }

    @Test
    fun aReceiverThatIsNotPutInLeavesTheReadsWhatTheyHeld() {
        wire.arrives(frames(1..2))
        aReadTakes(FRAME)
        reader.ended(StreamEnd.Known.PeerFinished)
        val refused = receive(feed())
        assertEquals(true, refused is PushInstall.Over, "$refused")
        assertSame<Any>(reads, reads.takeNow(FRAME))
        reads.readDone()
    }

    @Test
    fun aReceiverIsRefusedWhileAReadWaitsOrItsBlockRuns() {
        assertSame<Any>(NotNow, reads.takeNow(1))
        assertSame(PushInstall.Busy, receive(feed()))
    }

    private companion object {
        const val FRAME = 32
        const val CHUNK = 256
    }
}
