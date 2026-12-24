package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.quic.QuicLeft
import com.ditchoom.quic.QuicUnfinished
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.StreamAccount
import com.ditchoom.quic.quiche.core.conn.UndeliveredAtEnd
import com.ditchoom.quic.quiche.core.conn.unfinished
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.Shutdown

/** More datagrams than this left unsent are told as this many: a report counts them in an `Int`. */
internal const val DATAGRAM_COUNT_CAP = 1_000_000_000L

/** Why what a connection that [ended] left is unfinished: the way its close went, [asked] for as [how]. */
internal fun CloseOutcome.whyUnfinished(
    ended: EdgeEnd.Ended,
    how: Shutdown,
    asked: UnfinishedWhy,
): UnfinishedWhy =
    when (this) {
        is CloseOutcome.Drained -> UnfinishedWhy.Cut
        is CloseOutcome.LimitReached -> UnfinishedWhy.LimitReached
        is CloseOutcome.Immediate ->
            when (how) {
                is Shutdown.Graceful -> UnfinishedWhy.Overtaken
                is Shutdown.Immediate -> asked
            }
        is CloseOutcome.EndedFirst -> UnfinishedWhy.PeerGone(publicEndOf(end).asEnd())
        is CloseOutcome.NotAsked -> UnfinishedWhy.PeerGone(publicEndOf(ended.end).asEnd())
    }

/** What the ended connection left undelivered, as its own [QuicUnfinished], after what [above] says it left itself. */
internal fun CoreConnection.unfinishedOf(
    ended: EdgeEnd.Ended,
    why: UnfinishedWhy,
    name: Where.Link,
    above: QuicLayerAbove,
): List<Unfinished> {
    val datagrams = counts.datagramsDroppedAtClose.coerceAtMost(DATAGRAM_COUNT_CAP).toInt()
    val streams =
        when (val undelivered = ended.held.undelivered) {
            is UndeliveredAtEnd.Of -> undelivered.streams.list().map(StreamAccount::unfinished)
            is UndeliveredAtEnd.NotRead -> emptyList()
        }
    // The layer's own account of what it left, told first: it is the upper layer's word. It is shown what the connection holds.
    val layer = above.owed(name, why, QuicLeft(streams, datagrams))
    return if (streams.isEmpty() && datagrams == 0) layer else layer + QuicUnfinished(name, why, streams, datagrams)
}
