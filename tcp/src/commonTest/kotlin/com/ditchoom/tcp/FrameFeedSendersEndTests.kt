@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.FakeTcpConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The sender has finished: every whole frame that came before is handled to its end, also by a handler that waits on a worker, and its reply
 * goes out before the end is told. Only a reset, a close by this side or the limit of a write ends that wait. The test is the connection's
 * thread, the workers run on virtual time.
 */
class FrameFeedSendersEndTests {
    private val scheduler = TestCoroutineScheduler()
    private var onLoop = false
    private val log = ArrayList<String>()
    private val ends = ArrayList<End>()
    private val link = FakeTcpConnection()
    private val sending = ArrayList<RepliesOut>()

    private object Still : com.ditchoom.sansio.Clock {
        override fun now(): Nanos = Nanos(0L)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun feed(onFrame: suspend (Tick, TcpReply) -> Unit): FrameFeed<Tick> {
        val codec = TickCodec()
        return FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = 4096.bytes,
            handler =
                object : TcpFrameHandler<Tick> {
                    override suspend fun onFrame(
                        value: Tick,
                        reply: TcpReply,
                    ) = onFrame(value, reply)

                    override fun onEnd(end: End) {
                        log += "end, ${link.sent.remaining()} bytes sent"
                        ends += end
                    }
                },
            link = link.connection,
            memory = BufferFactory.managed(),
            clock = Still,
            replyCap = CAP.bytes,
            heldBoundNanos = Long.MAX_VALUE,
            watch = { _, _ -> },
            sent = { },
            received = { },
            failed = { },
            policy = DecodePolicy(SMALL.toLong(), 1_000L, 1_000L, 1_000L),
            scope = CoroutineScope(StandardTestDispatcher(scheduler)),
        )
    }

    /** On a connection's own thread; what the pass sends stays with the socket ([sending]). */
    private fun onAThread(feed: FrameFeed<Tick>): FrameFeed<Tick> {
        feed.attach(
            TestFeedPort(onLoop = { onLoop }, send = { _, out ->
                sending += out
                false
            }),
        )
        return feed
    }

    private fun tick(
        id: Int,
        size: Int,
    ) = Tick().also {
        it.id = id
        it.payload = size - TickCodec.HEADER
    }

    private fun frames(vararg sizes: Int): PlatformBuffer {
        val all = BufferFactory.managed().allocate(sizes.sum().bytes)
        sizes.forEachIndexed { i, size -> TickCodec().encode(all, tick(i + 1, size), EncodeContext.Empty) }
        all.resetForRead()
        return all
    }

    private fun FrameFeed<*>.pass(bytes: PlatformBuffer) {
        onLoop = true
        onChunk(bytes)
        onLoop = false
        scheduler.advanceUntilIdle()
    }

    private val gate = CompletableDeferred<Unit>()

    /** A small frame, answered in the pass, and a large one whose handler waits on a worker; then the sender finishes. */
    private fun waitsOnAWorkerAtTheSendersEnd(): FrameFeed<Tick> {
        val feed =
            onAThread(
                feed { t, reply ->
                    if (t.id == 2) {
                        try {
                            gate.await()
                        } catch (cancelled: CancellationException) {
                            log += "cancelled"
                            throw cancelled
                        }
                    }
                    reply.send(tick(t.id, SMALL), TickCodec())
                },
            )
        feed.pass(frames(SMALL, LARGE))
        feed.onEnd(End.PeerFinished)
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log, "at the sender's end")
        return feed
    }

    @Test
    fun aHandlerThatWaitsOnAWorkerGoesOnAndItsReplyLeavesBeforeTheEnd() {
        waitsOnAWorkerAtTheSendersEnd().let { }
        sending.single().sent()
        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        assertEquals(listOf("end, $SMALL bytes sent"), log)
        assertEquals(listOf<End>(End.PeerFinished), ends)
    }

    @Test
    fun aResetCancelsAHandlerThatWaitsOnAWorker() {
        waitsOnAWorkerAtTheSendersEnd().onEnd(End.PeerReset(EndCode.None))
        scheduler.advanceUntilIdle()
        assertEquals(setOf("end, 0 bytes sent", "cancelled"), log.toSet())
        assertIs<End.PeerReset>(ends.single())
    }

    @Test
    fun aCloseByThisSideCancelsAHandlerThatWaitsOnAWorker() {
        waitsOnAWorkerAtTheSendersEnd().onEnd(End.WeClosed(EndCode.None))
        scheduler.advanceUntilIdle()
        assertEquals(setOf("end, 0 bytes sent", "cancelled"), log.toSet())
        assertIs<End.WeClosed>(ends.single())
    }

    @Test
    fun aReplyPastTheWriteLimitCancelsAHandlerThatWaitsOnAWorker() {
        waitsOnAWorkerAtTheSendersEnd().let { }
        sending.single().notSent(DeadlinePassed(0L))
        scheduler.advanceUntilIdle()
        assertEquals(setOf("end, 0 bytes sent", "cancelled"), log.toSet())
        assertIs<DeadlinePassed>(((ends.single() as End.Lost).cause as LossCause.Failed).failure)
        assertEquals(false, link.isOpen, "whether the connection goes on")
    }

    // ---- a connection cut because a write was given up ----

    /** The write was a reply: it says why, whichever comes first. */
    @Test
    fun aCutByAReplyIsToldAsTheReplySays() {
        val feed = waitsOnAWorkerAtTheSendersEnd()
        feed.onCut(End.PeerReset(EndCode.None))
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log, "before the reply has said why")
        sending.single().notSent(DeadlinePassed(0L))
        scheduler.advanceUntilIdle()
        assertIs<DeadlinePassed>(((ends.single() as End.Lost).cause as LossCause.Failed).failure)
    }

    /** The write was somebody else's, and the replies are out: the end is told as it reads. */
    @Test
    fun aCutByAnotherWriteIsToldAsItReads() {
        val feed = waitsOnAWorkerAtTheSendersEnd()
        sending.single().sent()
        feed.onCut(End.PeerReset(EndCode.None))
        scheduler.advanceUntilIdle()
        assertIs<End.PeerReset>(ends.single())
    }

    /** The write was somebody else's while the socket had a reply, which went all the same. */
    @Test
    fun aCutBesideAReplyThatWentIsToldAsItReads() {
        val feed = waitsOnAWorkerAtTheSendersEnd()
        feed.onCut(End.PeerReset(EndCode.None))
        sending.single().sent()
        scheduler.advanceUntilIdle()
        assertIs<End.PeerReset>(ends.single())
    }

    // ---- a connection with no thread of its own: TLS, Apple, Node.js ----

    /** A handler gave up on a reply for want of room, those before it are on their way, and the sender finishes. */
    @Test
    fun repliesOnTheirWayLeaveBeforeTheEndOnAWorkerToo() {
        val source = FakeTcpConnection()
        source.enqueue(frames(SMALL))
        source.finish()
        link.stallSends()
        val feed =
            feed { _, reply ->
                repeat(CAP / SMALL) { reply.trySend(tick(it, SMALL), TickCodec()).orReturn { why -> error("no room: $why") } }
                withTimeoutOrNull(1.seconds) { reply.send(tick(200, SMALL), TickCodec()) }.let { }
            }
        assertEquals<TcpReceiving>(TcpReceiving.Receiving, feed.runOnWorkers(source))
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log, "while the socket has the replies")
        link.resumeSends()
        scheduler.advanceUntilIdle()
        assertEquals(listOf("end, $CAP bytes sent"), log)
        assertEquals(listOf<End>(End.PeerFinished), ends)
    }

    @Test
    fun aHandlerThatWaitsGoesOnAfterTheSendersEndOnAWorkerToo() {
        val source = FakeTcpConnection()
        source.enqueue(frames(LARGE))
        source.finish()
        val feed =
            feed { t, reply ->
                gate.await()
                reply.send(tick(t.id, SMALL), TickCodec())
            }
        assertEquals<TcpReceiving>(TcpReceiving.Receiving, feed.runOnWorkers(source))
        scheduler.advanceUntilIdle()
        assertEquals(emptyList(), log)
        gate.complete(Unit)
        scheduler.advanceUntilIdle()
        assertEquals(listOf("end, $SMALL bytes sent"), log)
        assertEquals(listOf<End>(End.PeerFinished), ends)
    }

    /** A read of the app has the link in the receiver's place: the connection ends and says so. Nothing is thrown where nobody can catch it. */
    @Test
    fun aReceiverThatCannotReadItsLinkEndsAndSaysWhy() {
        val source = FakeTcpConnection()
        val feed = feed { _, _ -> }
        assertEquals<TcpReceiving>(TcpReceiving.Receiving, feed.runOnWorkers(source))
        val app = CoroutineScope(StandardTestDispatcher(scheduler))
        val before = app.launch(start = CoroutineStart.UNDISPATCHED) { source.read { }.let { } }
        scheduler.advanceUntilIdle()
        assertIs<ReadInProgress>(assertIs<End.Threw>(ends.single()).cause)
        assertEquals(true, before.isActive, "the app's read goes on")
        before.cancel()
    }

    private companion object {
        const val SMALL = 64
        const val LARGE = 1024
        const val CAP = 1024
    }
}
