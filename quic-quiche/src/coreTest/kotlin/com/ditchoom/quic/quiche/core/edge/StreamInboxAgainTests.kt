package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.End
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A stream's receiver and its send queue share their connection's work inbox, whose items are their own links. The
 * test plays the loop, the handler lane and quiche, in the order a CI run met them: the receiver's lane hands its
 * read-again work back while the loop, in the same serve, wakes the stream's reader for bytes quiche still holds.
 */
class StreamInboxAgainTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
    private val stream = QuicStreamId(0L)
    private val other = QuicStreamId(4L)
    private val host = LoopInboxHost()
    private val lane = PlayedLane()
    private val receiver = TakesAll()
    private val outbox = StreamOutbox(host, stream, SenderGate(HandClock().clocks()))
    private val inbox = StreamInbox(host, stream, lane, receiver, QuicAppErrorCode(1L), NoRoomSource)

    @AfterTest
    fun letGo() {
        // The connection's end reaches the inbox, which gives its receive buffer back on the lane.
        inbox.gone(ConnEnd.Released)
        lane.runRest()
        outbox.letGo()
        host.idle.close()
    }

    @Test
    fun aSendQueuedWhileTheReceiverIsHandedBackTwiceStillReachesTheLoop() {
        table.entry(stream).park(inbox, Awaits.Reply)
        api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        inbox.retry(table)
        // The writer queues bytes: the send queue's feed goes into the inbox.
        outbox.queue(BufferFactory.deterministic().allocate(1_000.bytes), 0, WriteEnd.More)
        val feed = assertIs<OutboxFeed>(host.handed.single())
        // The lane's call returns and hands the inbox's read-again work to the loop.
        lane.runNext()
        // The loop, in the same serve, wakes the reader for more of what quiche holds; the lane's next call returns.
        api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        inbox.retry(table)
        lane.runNext()
        val ran = ArrayList<ConnWork>()
        host.loop.drain { ran += it }
        assertEquals(
            host.handed.toSet(),
            ran.toSet(),
            "every work handed to the loop runs; the send queue's feed (${feed in ran}) is how its bytes reach quiche",
        )
    }

    /** The end comes to the work the inbox queued and to the stream's parked reader, in this order: the receiver hears it once. */
    @Test
    fun theConnectionsEndIsToldOnceWithTheReadAgainWorkStillQueued() {
        table.entry(stream).park(inbox, Awaits.Reply)
        api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        inbox.retry(table)
        lane.runNext()
        host.loop.shut(ConnEnd.Released) { it.gone(ConnEnd.Released) }
        table.endAll(ConnEnd.Released)
        lane.runRest()
        assertEquals(1, receiver.ended.size)
        assertEquals(1, host.left, "the receiver's seat is given back once")
    }

    /**
     * The loop delivers more before it ran the read-again work of the call before, and the connection ends with that call out: the end
     * finds the work queued and the receiver busy, so the call's return is what tells the receiver, and gives the bytes it left back.
     */
    @Test
    fun theConnectionsEndIsToldAfterACallThatWasOutWithTheReadAgainWorkStillQueued() {
        val counted = RefusingFactory(IllegalStateException())
        val ending = LoopInboxHost(counted)
        val leaves = TakesNothing()
        val inbox = StreamInbox(ending, other, lane, leaves, QuicAppErrorCode(1L), NoRoomSource)
        table.entry(other).park(inbox, Awaits.Reply)
        repeat(2) {
            api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
            inbox.retry(table)
            if (it == 0) lane.runNext()
        }
        ending.loop.shut(ConnEnd.Released) { it.gone(ConnEnd.Released) }
        table.endAll(ConnEnd.Released)
        assertEquals(emptyList(), leaves.ended, "a call is out")
        lane.runRest()
        assertEquals(1, leaves.ended.size, "the receiver hears the end once")
        assertEquals(1, ending.left, "its seat is given back once")
        ending.idle.close()
        assertEquals(0, counted.unfreed(), "the bytes it left went back")
    }

    /** The stream's buffer refuses to show the bytes that came: the stream is given up on the loop, and the receiver hears that. */
    @Test
    fun aBufferThatThrowsInsideFailsTheStreamAndGoesBack() {
        val planted = ThrowingFactory(IllegalStateException("planted in the callback's buffer"))
        val refused = LoopInboxHost(planted)
        planted.armed = true
        val failing = StreamInbox(refused, other, lane, receiver, QuicAppErrorCode(1L), NoRoomSource)
        table.entry(other).park(failing, Awaits.Reply)
        api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        failing.retry(table)
        lane.runRest()
        assertEquals(listOf(End.WeReset(QuicAppErrorCode(1L)).toString()), receiver.ended.map { it.toString() })
        refused.idle.close()
        assertEquals(0, planted.unfreed())
        assertEquals(1, refused.left)
    }

    /** A frame cut short: its receiver waits for the rest, and the peer's end comes instead. */
    @Test
    fun aReceiverThatLeavesBytesHearsThePeersEndOnceNothingMoreCanCome() {
        val counted = RefusingFactory(IllegalStateException())
        val cut = LoopInboxHost(counted)
        val waits = TakesNothing()
        val inbox = StreamInbox(cut, other, lane, waits, QuicAppErrorCode(1L), NoRoomSource)
        table.entry(other).park(inbox, Awaits.Reply)
        api.streamRecvSteps.addLast(StreamRecvStep.data(3, true))
        table.entryOf(other).wakeReader(table)
        lane.runRest()
        assertEquals(listOf(End.PeerFinished.toString()), waits.ended.map { it.toString() })
        assertEquals(1, cut.left, "its seat is given back once")
        cut.idle.close()
        assertEquals(0, counted.unfreed())
    }

    /** Its reply did not fit: the bytes and the peer's end wait until the stream's send queue has room, and are offered again then. */
    @Test
    fun aReceiverThatLeavesBytesForWantOfRoomIsAskedAgainOnceThereIsSome() {
        val cut = LoopInboxHost()
        val replies = StreamOutbox(cut, other, SenderGate(HandClock().clocks()))
        replies.queue(BufferFactory.deterministic().allocate(OUTBOX_CAPACITY.bytes), 0, WriteEnd.More)
        val waits = TakesNothing()
        val inbox = StreamInbox(cut, other, lane, waits, QuicAppErrorCode(1L), replies)
        replies.listen(inbox)
        table.entry(other).park(inbox, Awaits.Reply)
        api.streamRecvSteps.addLast(StreamRecvStep.data(3, true))
        table.entryOf(other).wakeReader(table)
        lane.runRest()
        assertEquals(emptyList(), waits.ended)
        assertEquals(1, waits.offered)
        assertEquals(0, cut.left)
        // quiche takes what is queued.
        replies.loopEnters()
        while (replies.headPiece() > 0) replies.handed(replies.headPiece())
        replies.loopLeaves()
        val again = ArrayList<ConnWork>()
        cut.loop.drain { again += it }
        assertEquals(1, again.count { it !is OutboxFeed }, "the loop is asked to look again")
        inbox.retry(table)
        lane.runRest()
        assertEquals(2, waits.offered, "offered again once there was room")
        assertEquals(1, waits.ended.size)
        assertEquals(1, cut.left)
        replies.letGo()
        cut.idle.close()
    }

    @Test
    fun aReceiverThatThrowsAtTheEndGivesTheBufferAndItsSeatBack() {
        val counted = RefusingFactory(IllegalStateException())
        val quiet = LoopInboxHost(counted)
        val thrown = IllegalStateException("planted in onEnd")
        val failing = StreamInbox(quiet, other, lane, ThrowsAtTheEnd(thrown), QuicAppErrorCode(1L), NoRoomSource)
        failing.gone(ConnEnd.Released)
        assertSame(thrown, assertFailsWith<IllegalStateException> { lane.runRest() })
        assertEquals(0, counted.unfreed())
        assertEquals(1, quiet.left)
    }

    /** A connection whose loop is a real work inbox the test drains. */
    private class LoopInboxHost(
        override val bufferFactory: BufferFactory = leakedMemory(),
    ) : OutboxHost,
        InboxHost {
        override val sentInline = InlineRun()
        override val clocks: com.ditchoom.io.Clocks = HandClock().clocks()
        override var decodePolicy: com.ditchoom.io.decode.DecodePolicy = com.ditchoom.io.decode.DecodePolicy.Measured
        override val decodePlacement: com.ditchoom.io.decode.DecodeDemotions =
            com.ditchoom.io.decode
                .DecodeDemotions()

        /** What the connection keeps for its next read, until it ends. */
        val idle = IdleRead()

        override fun lentBytes() = LentBytes(idle, bufferFactory)

        override fun overranOnLoop(): String = "test"

        override fun overranSession(): String = "test"

        override val counts: com.ditchoom.quic.quiche.core.observe.ConnCounts =
            com.ditchoom.quic.quiche.core.observe
                .ConnCounts()

        val loop = WorkInbox<ConnWork, ConnEnd>()
        val handed = ArrayList<ConnWork>()

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
            when (val pushed = loop.push(work)) {
                is Shut -> work.gone(pushed.end)
                is Pushed.Open -> Unit
            }
        }

        override fun stopReading(
            stream: QuicStreamId,
            code: QuicAppErrorCode,
            why: AbortWhy,
        ) = Unit

        var left = 0

        override fun receiverLeft() {
            left++
        }
    }

    /** A handler lane whose calls the test runs, one at a time. */
    private class PlayedLane : CoroutineDispatcher() {
        private val steps = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = steps.addLast(block)

        fun runNext() = steps.removeFirst().run()

        fun runRest() {
            while (steps.isNotEmpty()) steps.removeFirst().run()
        }
    }

    private class TakesAll : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) {
            bytes.position(bytes.limit())
        }

        val ended = ArrayList<End>()

        override fun onEnd(end: End) {
            ended += end
        }
    }

    private class TakesNothing : QuicStreamReceiver {
        val ended = ArrayList<End>()
        var offered = 0

        override fun onBytes(bytes: ReadBuffer) {
            offered++
        }

        override fun onEnd(end: End) {
            ended += end
        }
    }

    private class ThrowsAtTheEnd(
        private val planted: Exception,
    ) : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) = Unit

        override fun onEnd(end: End) = throw planted
    }
}
