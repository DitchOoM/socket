package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldEnd
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.HeldStream
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.InHand
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    /** What a stream still holds for a reader at the end, as one chunk of pooled memory a test can tell the freeing of. */
    private fun heldChunk(): Pair<PlatformBuffer, HeldReads> {
        val chunk = BufferPool.io.allocate(CHUNK.bytes)
        return chunk to HeldReads(mapOf(STREAM.id to HeldStream(listOf(chunk), HeldEnd.Open)), emptyMap())
    }

    private fun isFreed(buffer: PlatformBuffer): Boolean = runCatching { buffer.get(0) }.isFailure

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
        val (chunk, held) = heldChunk()
        edge.giveUp()
        assertFalse(isFreed(chunk), "nothing is held yet")
        edge.ended(BY_PEER, held, NOT_ASKED, HandshakeFate.NotCompleted)
        assertTrue(isFreed(chunk), "the end freed what the caller who left had no reader for")
    }

    @Test
    fun aCallerGivingUpAfterTheEndFreesWhatItHoldsItself() {
        val edge = edgeState()
        val (chunk, held) = heldChunk()
        edge.ended(BY_PEER, held, NOT_ASKED, HandshakeFate.NotCompleted)
        assertFalse(isFreed(chunk), "the caller has not given the connection up")
        edge.giveUp()
        assertTrue(isFreed(chunk), "the give-up found the end and freed what it holds")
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
