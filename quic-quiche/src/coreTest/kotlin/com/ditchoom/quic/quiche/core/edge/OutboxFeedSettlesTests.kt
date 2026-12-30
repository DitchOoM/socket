package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.Nobody
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.quic.quiche.tape.TapeBook
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A feed that parked as its stream's writer because quiche could take nothing, and then settled in a later run (the FIN
 * taken) with no writable event in between, leaves no park behind: nothing wakes a stream whose send side is over, so a
 * park left would hold the entry for good. The runs are made by hand, in the order a CI run met them (a stopped read
 * between them), with quiche refusing the first write.
 */
class OutboxFeedSettlesTests {
    private val stub = StubQuicheApi()

    // The core's calls on quiche go through the tape, so a red run keeps what quiche answered.
    private val api = TapeBook.api(stub)
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
    private val stream = QuicStreamId(0L)
    private val host = Host()
    private val outbox = StreamOutbox(host, stream, SenderGate(HandClock().clocks()))

    private class Host : OutboxHost {
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory = leakedMemory()
        val handed = ArrayList<ConnWork>()

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
        }
    }

    @Test
    fun aFeedThatParkedBlockedAndThenTakesTheFinLeavesNoWriterAndTheSpentStreamIsCollected() {
        table.entry(stream)
        outbox.queue(BufferFactory.deterministic().allocate(64.bytes), 0, WriteEnd.Finish)
        val feed = host.handed.filterIsInstance<OutboxFeed>().first()
        stub.connStreamSendResult = QUICHE_ERR_DONE
        feed.drainAndPark(table)
        assertSame(feed, table.writerOf(stream), "quiche took nothing, so the feed waits as the stream's writer")
        // Our stop of reading, then the FIN going in a run quiche reports no writable event for.
        table.receiveEnded(stream, Side.Stopped)
        stub.connStreamSendResult = null
        feed.drainAndPark(table)
        assertSame(Nobody, table.writerOf(stream), "the stream's send side is over; the feed still holds the writer park")
        assertEquals(0, table.liveStreams(), "a Stopped and Finished stream stays in the table")
    }

    /**
     * The queue's bytes went before its FIN was asked for, so the stream's entry holds the queue. The FIN then ends the spent stream before the
     * queue lets go: the entry, which waits for the next stream, must not keep the queue, nor the receiver that listens to it.
     */
    @Test
    fun theEntryOfAFinishedStreamHoldsNothingOfItWhileItWaitsForTheNext() {
        val entry = table.entry(stream)
        outbox.queue(BufferFactory.deterministic().allocate(64.bytes), 0, WriteEnd.More)
        val feed = host.handed.filterIsInstance<OutboxFeed>().first()
        feed.drainAndPark(table)
        assertSame(feed, entry.holder, "the queue is open and quiche took all of it")
        table.receiveEnded(stream, Side.Finished)
        outbox.finishAsked()
        feed.drainAndPark(table)
        assertEquals(0, table.liveStreams(), "both sides are over")
        assertSame(Nobody, entry.holder, "the spent stream's queue is still held")
    }
}
