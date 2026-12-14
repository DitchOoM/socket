package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldReads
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
                BufferFactory.network().allocate(ALPN.bytes),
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
                BufferFactory.network().allocate(ALPN.bytes),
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

    private class Read(
        var taken: InHand,
    ) : Waiter {
        override fun retry(table: StreamTable): Retry = Retry.Settled

        override fun connectionEnded(end: ConnEnd) = Unit

        override fun inHand(): InHand = taken
    }

    private companion object {
        const val ALPN = 32
        val STREAM = QuicStreamId(1L)
        val NOTHING_HELD = HeldReads(emptyMap(), emptyMap())
        val BY_PEER = ConnEnd.ByPeerTransport(QuicError.NoError)
        val NOT_ASKED = CloseOutcome.NotAsked
    }
}
