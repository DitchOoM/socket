package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.socket.loop.WorkInbox
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.StreamRecvStep
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.testDriverActions
import com.ditchoom.socket.quic.core.stream.EarlyCopy
import com.ditchoom.socket.quic.core.stream.StreamIo
import com.ditchoom.socket.quic.core.stream.StreamTable
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.testing.testLoopMemory
import com.ditchoom.socket.quic.network
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A stream's receiver and its send queue share their connection's work inbox, whose items are their own links. The
 * test plays the loop, the handler lane and quiche, in the order a CI run met them: the receiver's lane hands its
 * read-again work back while the loop, in the same serve, wakes the stream's reader for bytes quiche still holds.
 */
class StreamInboxAgainTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, QuicAppErrorCode(0L), testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off)
    private val stream = QuicStreamId(0L)
    private val host = LoopInboxHost()
    private val lane = PlayedLane()
    private val outbox = StreamOutbox(host, stream, SenderGate())
    private val inbox = StreamInbox(host, stream, lane, TakesAll(), QuicAppErrorCode(1L))

    @AfterTest
    fun letGo() = outbox.letGo()

    @Test
    fun aSendQueuedWhileTheReceiverIsHandedBackTwiceStillReachesTheLoop() {
        table.entry(stream).parkReader(inbox)
        api.streamRecvSteps.addLast(StreamRecvStep.data(100, false))
        inbox.retry(table)
        // The writer queues bytes: the send queue's feed goes into the inbox.
        outbox.queue(BufferFactory.network().allocate(1_000), 0, WriteEnd.More)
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

    /** A connection whose loop is a real work inbox the test drains. */
    private class LoopInboxHost :
        OutboxHost,
        InboxHost {
        override val pool = EdgePool(BufferFactory.network(), IdleBuffers())
        override val budget = SendBudget()
        val loop = WorkInbox<ConnWork, ConnEnd>()
        val handed = ArrayList<ConnWork>()

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
            loop.push(work)
        }

        override fun stopReading(
            stream: QuicStreamId,
            code: QuicAppErrorCode,
        ) = Unit

        override fun receiverLeft() = Unit
    }

    /** A handler lane whose calls the test runs, one at a time. */
    private class PlayedLane : CoroutineDispatcher() {
        private val steps = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = steps.addLast(block)

        fun runNext() = steps.removeFirst().run()
    }

    private class TakesAll : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) {
            bytes.position(bytes.limit())
        }

        override fun onEnd(end: End) = Unit
    }
}
