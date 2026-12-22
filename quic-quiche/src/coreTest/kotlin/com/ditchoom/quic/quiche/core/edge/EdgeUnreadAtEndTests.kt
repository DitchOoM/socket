package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldEnd
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.HeldStream
import com.ditchoom.quic.quiche.core.conn.Rested
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.InHand
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A read that was handed bytes when the connection ended keeps its stream unread until its caller takes them, so a block
 * waiting on [QuicUnreadAtClose.AllRead] is not cancelled between the hand-off and the read's return.
 */
class EdgeUnreadAtEndTests {
    @Test
    fun aStreamWhoseBytesAReadStillHoldsStaysUnreadUntilTheReadReturns() {
        val edge =
            EdgeState(
                BufferFactory.deterministic().allocate(ALPN.bytes),
                TraceCapture.Off,
                TicketHome.NotKept,
                ChainHome.NotKept,
                watch = EdgeWatch(Clocks.System.marks),
            )
        val read = Read(InHand.Yes)
        edge.handed.add(STREAM, read)
        edge.ended(BY_PEER, NOTHING_HELD, NOT_ASKED, HandshakeFate.NotCompleted)
        assertEquals<QuicUnreadAtClose>(QuicUnreadAtClose.Unread(setOf(STREAM)), edge.unread.value)
        read.taken = InHand.No
        edge.returned(STREAM)
        assertEquals<QuicUnreadAtClose>(QuicUnreadAtClose.AllRead, edge.unread.value)
    }

    @Test
    fun aReadWhoseCallerTookItsBytesBeforeTheEndWasPublishedLeavesNothingUnread() {
        val edge =
            EdgeState(
                BufferFactory.deterministic().allocate(ALPN.bytes),
                TraceCapture.Off,
                TicketHome.NotKept,
                ChainHome.NotKept,
                watch = EdgeWatch(Clocks.System.marks),
            )
        val read = Read(InHand.Yes)
        edge.handed.add(STREAM, read)
        // The caller took its bytes and returned before the end was published, finding nothing to leave yet.
        read.taken = InHand.No
        edge.returned(STREAM)
        edge.ended(BY_PEER, NOTHING_HELD, NOT_ASKED, HandshakeFate.NotCompleted)
        assertEquals<QuicUnreadAtClose>(QuicUnreadAtClose.AllRead, edge.unread.value)
    }

    /** What a stream still holds for a reader at the end. */
    private fun heldBytes(): HeldReads {
        val from = BufferFactory.Default.allocate(CHUNK.bytes)
        return HeldReads(mapOf(STREAM.id to HeldStream(listOf(Rested.of(from, 0, CHUNK)), HeldEnd.Open, BufferPool.io)), emptyMap())
    }

    private fun edgeState() =
        EdgeState(
            BufferFactory.deterministic().allocate(ALPN.bytes),
            TraceCapture.Off,
            TicketHome.NotKept,
            ChainHome.NotKept,
            watch = EdgeWatch(Clocks.System.marks),
        )

    @Test
    fun aCallerGivingUpBeforeTheEndHasTheEndFreeWhatItHolds() {
        val edge = edgeState()
        val held = heldBytes()
        edge.giveUp()
        assertEquals(CHUNK.toLong(), held.unread().bytes, "nothing has ended yet")
        edge.ended(BY_PEER, held, NOT_ASKED, HandshakeFate.NotCompleted)
        assertEquals(0L, held.unread().bytes, "the end let go of what the caller who left had no reader for")
    }

    @Test
    fun aCallerGivingUpAfterTheEndFreesWhatItHoldsItself() {
        val edge = edgeState()
        val held = heldBytes()
        edge.ended(BY_PEER, held, NOT_ASKED, HandshakeFate.NotCompleted)
        assertEquals(CHUNK.toLong(), held.unread().bytes, "the caller has not given the connection up")
        edge.giveUp()
        assertEquals(0L, held.unread().bytes, "the give-up found the end and let go of what it holds")
    }

    private class Read(
        var taken: InHand,
    ) : Waiter {
        override fun retry(table: StreamTable): Retry = Retry.Settled

        override fun connectionEnded(end: ConnEnd) = Unit

        override fun inHand(): InHand = taken
    }

    private companion object {
        const val ALPN = 32
        const val CHUNK = 16
        val STREAM = QuicStreamId(1L)
        val NOTHING_HELD = HeldReads(emptyMap(), emptyMap())
        val BY_PEER = ConnEnd.ByPeerTransport(QuicError.NoError)
        val NOT_ASKED = CloseOutcome.NotAsked
    }
}
