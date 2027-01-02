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
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.virtualClocks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Who may use the replies of a [FrameFeed], and when its end is told: every order is forced. The test is the connection's thread, the
 * workers are a scope on virtual time, and a thread of a handler's own is a dispatcher whose work the test runs where it says.
 */
class FrameFeedOrdersTests {
    private val scheduler = TestCoroutineScheduler()
    private var onLoop = false

    /** The frames handled, the replies that went out and the end, in order. */
    private val log = ArrayList<String>()
    private var end: Any = NotEnded

    private object NotEnded

    private object Still : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private class NoMemory : RuntimeException("no memory")

    /** Memory that counts what is out and what is written into it, says when it is made ready to read, and can run out. */
    private inner class Memory(
        private val afterFlip: () -> Unit = {},
    ) : BufferFactory by BufferFactory.managed() {
        var made = 0L
        var written = 0L
        var largest = 0L
        var out = 0
        var empty = false
        val wrong = ArrayList<String>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (empty) throw NoMemory()
            made += size.inWholeBytes
            largest = maxOf(largest, size.inWholeBytes)
            out++
            return Told(BufferFactory.managed().allocate(size, byteOrder))
        }

        private inner class Told(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            CloseableBuffer,
            BufferWrapper {
            override var isFreed = false

            override fun wrapped(): PlatformBuffer = inner

            override fun resetForRead() {
                inner.resetForRead()
                afterFlip()
            }

            override fun write(buffer: ReadBuffer) {
                written += buffer.remaining()
                inner.write(buffer)
            }

            override fun writeInt(value: Int): WriteBuffer {
                if (isFreed) wrong += "written out of turn"
                return inner.writeInt(value)
            }

            override fun freeNativeMemory() {
                if (isFreed) wrong += "given back twice" else out--
                isFreed = true
            }
        }
    }

    private val memory = Memory()
    private val link = FakeTcpConnection()

    private fun port() =
        TestFeedPort(onLoop = { onLoop }, send = { bytes, _ ->
            ids(bytes).forEach { log += "answer $it" }
            true
        })

    private fun feed(
        memory: BufferFactory = this.memory,
        port: TestFeedPort = port(),
        link: TcpConnection = this.link.connection,
        replyCap: Int = 4096,
        onFrame: suspend (Tick, TcpReply) -> Unit,
    ): FrameFeed<Tick> {
        val codec = TickCodec()
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = (1 shl 20).bytes,
            handler =
                object : TcpFrameHandler<Tick> {
                    override suspend fun onFrame(
                        value: Tick,
                        reply: TcpReply,
                    ) = onFrame(value, reply)

                    override fun onEnd(end: End) {
                        // What a worker sent before is on the link, in its order.
                        answersOnTheLink()
                        log += "end"
                        this@FrameFeedOrdersTests.end = end
                    }
                },
            link = link,
            memory = memory,
            clock = Still,
            replyCap = replyCap.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
            policy = DecodePolicy(SMALL.toLong(), 1_000L, 1_000L, 1_000L),
            scope = CoroutineScope(StandardTestDispatcher(scheduler)),
        ).also { it.attach(port) }
    }

    /** The answers workers wrote to [link] since the last look, into [log]. */
    private fun answersOnTheLink() {
        val sent = link.sent
        while (sent.remaining() > 0) ids(sent).forEach { log += "answer $it" }
    }

    private fun frames(vararg sizes: Int): PlatformBuffer = numbered(1, *sizes)

    private fun numbered(
        first: Int,
        vararg sizes: Int,
    ): PlatformBuffer {
        val all = BufferFactory.managed().allocate(sizes.sum().bytes)
        sizes.forEachIndexed { i, size -> TickCodec().encode(all, tick(first + i, size), EncodeContext.Empty) }
        all.resetForRead()
        return all
    }

    private fun tick(
        id: Int,
        size: Int,
    ) = Tick().also {
        it.id = id
        it.payload = size - TickCodec.HEADER
    }

    private fun FrameFeed<*>.pass(bytes: PlatformBuffer): ChunkUse {
        onLoop = true
        return try {
            onChunk(bytes)
        } finally {
            onLoop = false
        }
    }

    private fun ids(bytes: ReadBuffer): List<Int> {
        val ids = ArrayList<Int>()
        while (bytes.remaining() >= TickCodec.HEADER) {
            val size = bytes.readInt()
            ids += bytes.readInt()
            bytes.position(minOf(bytes.limit(), bytes.position() + size - TickCodec.HEADER))
        }
        return ids
    }

    // ---- who may use the replies ----

    /**
     * Two small frames in a chunk. The first is answered in the pass, the second's handler answers inside `withContext`: that block
     * runs on its own thread while the connection's thread takes the queue to send it. The order is forced: the block runs between
     * the two steps of the take.
     */
    private fun aReplyFromAnotherDispatcher(secondReply: Int) {
        val elsewhere = ArrayList<Runnable>()
        val there =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    elsewhere += block
                }
            }
        val memory =
            Memory {
                if (elsewhere.isNotEmpty()) {
                    val was = onLoop
                    onLoop = false
                    elsewhere.removeAt(0).run()
                    onLoop = was
                }
            }
        val got = ArrayList<Int>()
        val seen = ArrayList<String>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { bytes, _ ->
                if ((bytes as CloseableBuffer).isFreed) seen += "a buffer of another turn"
                got += ids(bytes)
                true
            })
        val feed =
            feed(memory, port) { t, reply ->
                if (t.id == 1) {
                    reply.send(t, TickCodec())
                } else {
                    withContext(there) { reply.send(tick(2, secondReply), TickCodec()) }
                }
            }
        feed.pass(frames(SMALL, SMALL))
        do {
            scheduler.advanceUntilIdle()
            while (elsewhere.isNotEmpty()) elsewhere.removeAt(0).run()
            scheduler.advanceUntilIdle()
        } while (elsewhere.isNotEmpty())
        val rest = link.sent
        while (rest.remaining() > 0) got += ids(rest)
        assertEquals(emptyList(), seen)
        assertEquals(emptyList(), memory.wrong)
        assertEquals(listOf(1, 2), got, "answers sent")
    }

    @Test
    fun aSmallReplyFromAnotherDispatcherWhileThePassSends() = aReplyFromAnotherDispatcher(SMALL)

    @Test
    fun aLargerReplyFromAnotherDispatcherWhileThePassSends() = aReplyFromAnotherDispatcher(4 * SMALL)

    /** A handler that starts two children in the pass: both go on once the pass is over. */
    @Test
    fun everyChildOfAHandlerThatSuspendedInThePassGoesOn() {
        val port = port()
        val feed =
            feed(port = port) { t, reply ->
                if (t.id == 1) {
                    coroutineScope {
                        launch { reply.send(tick(11, SMALL), TickCodec()) }
                        launch { reply.send(tick(12, SMALL), TickCodec()) }
                    }
                }
                reply.send(tick(t.id, SMALL), TickCodec())
            }
        feed.pass(frames(SMALL, SMALL))
        // Both children were started on the connection's thread, so it runs them, in order.
        while (port.posted.isNotEmpty()) {
            onLoop = true
            port.posted.removeAt(0).run()
            onLoop = false
            scheduler.advanceUntilIdle()
        }
        answersOnTheLink()
        assertEquals(listOf("answer 11", "answer 12", "answer 1", "answer 2"), log)
    }

    /** A reply asked for while another one is being written finds the queue taken, and leaves the memory being written alone. */
    @Test
    fun aReplyAskedForInsideAnother() {
        val inner = ArrayList<Outcome<Unit, Failure>>()
        val feed =
            feed { t, reply ->
                reply
                    .trySend(SMALL.bytes) { out ->
                        inner += reply.trySend(tick(t.id, 2048), TickCodec())
                        out.writeInt(SMALL)
                        out.writeInt(t.id)
                        out.position(out.position() + SMALL - TickCodec.HEADER)
                    }.orReturn { error("no room: $it") }
            }
        feed.pass(frames(SMALL))
        assertEquals(emptyList(), memory.wrong)
        assertIs<Busy>(inner.single().fold({ it }, { it }))
        assertEquals(listOf("answer 1"), log)
    }

    /**
     * The peer has the first answer and sends its next frame before the socket's side said that it is done with the queue: a `trySend` is
     * refused and leaves what the socket reads alone, a `send` waits, and its answer leaves once the queue is free.
     */
    @Test
    fun aFrameThatOvertakesTheWordThatItsForerunnersAnswerIsOut() {
        val told = ArrayList<RepliesOut>()
        val tried = ArrayList<Outcome<Unit, Failure>>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { bytes, out ->
                ids(bytes).forEach { log += "answer $it" }
                told += out
                false
            })
        val feed =
            feed(port = port) { t, reply ->
                tried += reply.trySend(t, TickCodec())
                if (t.id == 2) reply.send(t, TickCodec())
            }
        feed.pass(frames(SMALL))
        feed.pass(numbered(2, SMALL))
        scheduler.advanceUntilIdle()
        assertEquals(listOf<Any>(Unit, BusyKind.Queue), tried.map { came -> came.fold({ it }, { (it as Busy).what }) })
        assertEquals(listOf("answer 1"), log)
        told.single().sent()
        scheduler.advanceUntilIdle()
        answersOnTheLink()
        assertEquals(listOf("answer 1", "answer 2"), log)
        assertEquals(emptyList(), memory.wrong)
    }

    /** An encoder that throws half way: nothing of that reply leaves, and the next one does. */
    @Test
    fun anEncoderThatThrowsLeavesNoPartOfItsReply() {
        val throws =
            object : Encoder<Tick> {
                override fun wireSize(
                    value: Tick,
                    context: EncodeContext,
                ): WireSize = WireSize.exact(SMALL.bytes)

                override fun encode(
                    buffer: WriteBuffer,
                    value: Tick,
                    context: EncodeContext,
                ) {
                    buffer.writeInt(SMALL)
                    throw NoMemory()
                }
            }
        val sizes = ArrayList<Int>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { bytes, _ ->
                sizes += bytes.remaining()
                true
            })
        val feed =
            feed(port = port) { t, reply ->
                try {
                    reply.trySend(t, throws).let { }
                } catch (_: NoMemory) {
                    reply.trySend(t, TickCodec()).orReturn { error("no room: $it") }
                }
            }
        feed.pass(frames(SMALL))
        assertEquals(listOf(SMALL), sizes)
    }

    /** A reply kept past the connection's end is refused and takes no memory. */
    @Test
    fun aReplyAfterTheEnd() {
        val kept = ArrayList<TcpReply>()
        val feed = feed { _, reply -> kept += reply }
        feed.pass(frames(SMALL))
        feed.onEnd(End.PeerReset(EndCode.None))
        assertIs<Failure>(kept.single().trySend(tick(1, SMALL), TickCodec()).fold({ it }, { it }))
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** A handler gives up on a reply that finds no room: the replies before it leave all the same. */
    @Test
    fun aSendThatGivesUpLeavesTheRepliesBeforeItAlone() {
        val feed =
            feed(replyCap = 1024) { t, reply ->
                repeat(1024 / SMALL) { reply.trySend(tick(100 + it, SMALL), TickCodec()).orReturn { why -> error("no room: $why") } }
                withTimeoutOrNull(1.seconds) { reply.send(tick(200, SMALL), TickCodec()) } ?: run { log += "gave up at ${t.id}" }
            }
        link.stallSends()
        feed.pass(frames(LARGE))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("gave up at 1"), log)
        link.resumeSends()
        scheduler.advanceUntilIdle()
        answersOnTheLink()
        assertEquals(listOf("gave up at 1") + List(1024 / SMALL) { "answer ${100 + it}" }, log)
    }

    // ---- a write that failed ----

    /** A worker's replies meet a write that passes its bound with nothing out: the feed ends, and says so. */
    @Test
    fun aWorkersReplyThatPassesTheWriteBoundIsNotLostInSilence() {
        val bounded = FakeTcpConnection(Deadline.UntilClosed, Deadline.Within(1.seconds), scheduler.virtualClocks())
        val feed = feed(link = bounded.connection) { t, reply -> reply.send(tick(t.id, SMALL), TickCodec()) }
        bounded.stallSends()
        feed.pass(frames(LARGE))
        scheduler.advanceUntilIdle()
        assertIs<End.Lost>(end)
        assertEquals(listOf("end"), log)
        assertEquals(false, bounded.isOpen, "whether the connection goes on without its answer")
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** The socket fails under a pass's replies, at once or later: the feed ends with that failure and cuts the connection. */
    private fun theSocketFailsUnderThePass(later: Boolean) {
        val told = ArrayList<RepliesOut>()
        val port =
            TestFeedPort(onLoop = { onLoop }, send = { _, out ->
                if (later) told += out else out.notSent(DeadlinePassed(0L))
                false
            })
        val feed = feed(port = port) { t, reply -> reply.send(tick(t.id, SMALL), TickCodec()) }
        feed.pass(frames(SMALL))
        told.forEach { it.notSent(DeadlinePassed(0L)) }
        assertIs<DeadlinePassed>(((end as End.Lost).cause as LossCause.Failed).failure)
        assertEquals(false, link.isOpen, "whether the connection goes on without its answer")
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    @Test
    fun theSocketFailsUnderThePassAtOnce() = theSocketFailsUnderThePass(later = false)

    @Test
    fun theSocketFailsUnderThePassLater() = theSocketFailsUnderThePass(later = true)

    /** The same for a big reply: the handler that sent it is cancelled, and does not go on as if it was sent. */
    @Test
    fun aBigReplyTheSocketFails() {
        val port = port().also { it.onWrite = { _, _ -> Outcome.failed<SendFailed>(DeadlinePassed(0L)) } }
        val feed =
            feed(port = port, replyCap = 1024) { t, reply ->
                reply.send(tick(t.id, 8 * 1024), TickCodec())
                log += "sent"
            }
        feed.pass(frames(SMALL))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("end"), log)
        assertIs<DeadlinePassed>(((end as End.Lost).cause as LossCause.Failed).failure)
        assertEquals(false, link.isOpen, "whether the connection goes on without its answer")
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    // ---- a frame in many pieces ----

    private fun inPieces(
        size: Int,
        piece: Int,
    ) {
        val feed = feed { t, _ -> log += "frame ${t.id}" }
        val all = frames(size)
        var at = 0
        while (at < size) {
            val next = minOf(size, at + piece)
            all.setLimit(next)
            all.position(at)
            feed.pass(all)
            scheduler.advanceUntilIdle()
            at = next
        }
        assertEquals(listOf("frame 1"), log)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** What a frame that comes in small pieces costs: the bytes copied for it, against its size. */
    @Test
    fun aFrameInManyPiecesIsCopiedAtMostThreeTimes() {
        for (size in listOf(256 * 1024, 256 * 1024 + 4, 256 * 1024 - 4, 5_000, 12_300)) {
            log.clear()
            val before = memory.written
            inPieces(size, 1024)
            val copied = memory.written - before
            assertEquals(true, copied <= 3L * size, "copied $copied bytes for a frame of $size in pieces of 1024")
        }
    }

    /** The first bytes of a frame that says it is long: the memory held follows what came. */
    @Test
    fun aLongFrameThatOnlyBeganHoldsLittle() {
        val feed = feed { _, _ -> }
        val all = frames(1 shl 20)
        all.setLimit(5)
        feed.pass(all)
        scheduler.advanceUntilIdle()
        assertEquals(4096L, memory.largest, "the largest buffer for 5 bytes")
        all.setLimit(8 * 1024)
        all.position(5)
        feed.pass(all)
        scheduler.advanceUntilIdle()
        assertEquals(true, memory.largest <= 4L * 8 * 1024, "the largest buffer for 8 KiB: ${memory.largest}")
    }

    // ---- the end ----

    /** The sender finished while a worker is behind: every whole frame is answered, then the end is told. */
    @Test
    fun framesBeforeTheEndAreAnsweredBeforeItIsTold() {
        val feed = feed { t, reply -> reply.send(tick(t.id, SMALL), TickCodec()) }
        feed.pass(numbered(1, LARGE))
        feed.pass(numbered(2, SMALL, LARGE))
        feed.onEnd(End.PeerFinished)
        assertEquals(emptyList(), log)
        scheduler.advanceUntilIdle()
        assertEquals(listOf("answer 1", "answer 2", "answer 3", "end"), log)
        assertEquals(End.PeerFinished, end)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** The sender finished while a handler waits, with a frame behind it in the same chunk and another in a later one. */
    @Test
    fun aHandlerThatWaitsAtTheEndGoesOnAndTheFramesAfterItToo() {
        val gate = CompletableDeferred<Unit>()
        val feed =
            feed { t, reply ->
                if (t.id == 1) gate.await()
                reply.send(tick(t.id, SMALL), TickCodec())
            }
        feed.pass(numbered(1, SMALL, SMALL))
        feed.pass(numbered(3, SMALL))
        feed.onEnd(End.PeerFinished)
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log)
        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        assertEquals(listOf("answer 1", "answer 2", "answer 3", "end"), log)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** A connection that breaks after its sender finished ends at once: the handler that waits is cancelled, the end is the later one. */
    @Test
    fun aFailureAfterTheSendersEndEndsAtOnce() {
        val never = CompletableDeferred<Unit>()
        val feed = feed { _, _ -> never.await() }
        feed.pass(frames(SMALL, SMALL))
        feed.onEnd(End.PeerFinished)
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log)
        feed.onEnd(End.PeerReset(EndCode.None))
        scheduler.advanceUntilIdle()
        assertEquals(listOf("end"), log)
        assertIs<End.PeerReset>(end)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    // ---- memory that cannot be had ----

    /** No memory for a chunk a worker is to have: the feed ends with that, and gives back what it held. */
    @Test
    fun noMemoryForAChunkOfAWorkers() {
        val feed = feed { _, _ -> }
        val all = frames(LARGE)
        all.setLimit(100)
        feed.pass(all)
        scheduler.advanceUntilIdle()
        memory.empty = true
        all.setLimit(200)
        all.position(100)
        assertEquals(ChunkUse.Pause, feed.pass(all))
        scheduler.advanceUntilIdle()
        assertIs<End.Threw>(end)
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    /** No memory for the part of a frame behind a handler that waited: the feed ends with that, and gives the chunk back. */
    @Test
    fun noMemoryForWhatIsLeftBehindAHandlerThatWaited() {
        val gate = CompletableDeferred<Unit>()
        val back = ArrayList<PlatformBuffer>()
        val feed = feed(port = TestFeedPort(onLoop = { onLoop }, givenBack = { back += it })) { _, _ -> gate.await() }
        val all = frames(SMALL, SMALL)
        all.setLimit(SMALL + 10)
        assertEquals(ChunkUse.Kept, feed.pass(all))
        memory.empty = true
        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        assertIs<End.Threw>(end)
        assertEquals(1, back.size, "chunks given back")
        assertEquals(0, memory.out, "buffers the feed kept")
    }

    private companion object {
        const val SMALL = 64
        const val LARGE = 1024
    }
}
