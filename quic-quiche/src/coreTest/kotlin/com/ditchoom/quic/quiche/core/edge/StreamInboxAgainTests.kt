package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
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
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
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
    fun letGo() {
        // The connection's end reaches the inbox, which gives its receive buffer back on the lane.
        inbox.gone(ConnEnd.Released)
        lane.runRest()
        outbox.letGo()
    }

    @Test
    fun aSendQueuedWhileTheReceiverIsHandedBackTwiceStillReachesTheLoop() {
        table.entry(stream).parkReader(inbox)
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

    /** A connection whose loop is a real work inbox the test drains. */
    private class LoopInboxHost :
        OutboxHost,
        InboxHost {
        override val bufferFactory: BufferFactory = leakedMemory()
        override val clocks: com.ditchoom.io.Clocks = com.ditchoom.io.Clocks.System
        override var decodePolicy: com.ditchoom.io.decode.DecodePolicy = com.ditchoom.io.decode.DecodePolicy.Measured
        override val decodePlacement: com.ditchoom.io.decode.DecodeDemotions =
            com.ditchoom.io.decode
                .DecodeDemotions()

        override fun overranOnLoop(): String = "test"

        override fun overranSession(): String = "test"

        override val counts: com.ditchoom.quic.quiche.core.observe.ConnCounts =
            com.ditchoom.quic.quiche.core.observe
                .ConnCounts()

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
            why: AbortWhy,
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

        fun runRest() {
            while (steps.isNotEmpty()) steps.removeFirst().run()
        }
    }

    private class TakesAll : QuicStreamReceiver {
        override fun onBytes(bytes: ReadBuffer) {
            bytes.position(bytes.limit())
        }

        override fun onEnd(end: End) = Unit
    }
}
