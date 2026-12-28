package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A feed parked on the stream's window, woken when the window opens, that takes everything and settles in that wake (not
 * in a run of its own) leaves the queue's open chunk to the connection's end: the entry is told to hold it, exactly as a
 * run that settles tells it. Without that, the connection ending first finds nobody holding the chunk and it never goes back.
 */
class OutboxFeedWokenSettlesTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
    private val stream = QuicStreamId(0L)
    private val tracked = TrackedFactory()
    private val host = Host()
    private val outbox = StreamOutbox(host, stream, SenderGate(HandClock().clocks()))

    private inner class Host : OutboxHost {
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory get() = tracked
        val handed = ArrayList<ConnWork>()

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
        }
    }

    @Test
    fun aFeedThatSettlesWhenItsWindowOpensLeavesItsOpenChunkToTheConnectionsEnd() {
        table.entry(stream)
        // A little, with more to follow: the queue's last chunk stays open for the next write to join.
        outbox.queue(BufferFactory.deterministic().allocate(64.bytes), 0, WriteEnd.More)
        val feed = host.handed.filterIsInstance<OutboxFeed>().first()
        api.connStreamSendResult = QUICHE_ERR_DONE
        feed.drainAndPark(table)
        // The window opens: quiche takes everything in the wake, which settles the feed.
        api.connStreamSendResult = null
        table.entry(stream).wakeWriter(table)
        assertTrue(tracked.live() > 0, "the open chunk is still the queue's, which a later write may join")
        table.endAll(ConnEnd.LoopStopped)
        assertEquals(0, tracked.live(), "the connection's end found the open chunk held, and gave it back")
    }
}
