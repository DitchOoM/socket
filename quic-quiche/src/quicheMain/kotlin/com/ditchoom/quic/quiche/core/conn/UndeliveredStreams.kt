package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_SENT
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import com.ditchoom.quic.quiche.core.stream.DroppedFrom
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable

/** What an ended connection knows of what its streams still owed the peer. */
internal sealed interface UndeliveredAtEnd {
    /** The end was not read out: quiche threw in it, or there was no connection. */
    data object NotRead : UndeliveredAtEnd

    class Of(
        val streams: UndeliveredStreams,
    ) : UndeliveredAtEnd
}

/** One stream's account: [written] bytes its writes were told are taken, of which [sent] went into a packet and [acked] were acknowledged. */
internal class StreamAccount(
    val stream: QuicStreamId,
    val written: Long,
    val sent: Long,
    val acked: Long,
)

/** Whether a finished stream's end may be what the peer had not acknowledged. */
private enum class EndHeard { Yes, Unknown }

/** What quiche counted of a stream's send side when it was last asked, and whether the stream's end may be unheard. */
private class OfQuiche(
    val written: Long,
    val sent: Long,
    val acked: Long,
    val end: EndHeard,
)

/**
 * The streams whose send side still owed the peer something when the connection ended, from the connection's [SendBook] and
 * quiche's counts, which are read once inside at the end. Per stream the bytes its writes were told are taken, put in a packet and
 * acknowledged; a stream with nothing unacknowledged is not listed. One whose bytes were all acknowledged is listed when our FIN
 * never went to quiche, or when quiche still waits to hear of something and no stream's bytes are it: then the end of a finished
 * stream is not known to have arrived. [list] is asked again once the last queue is over, by any thread.
 */
@Published
internal class UndeliveredStreams private constructor(
    private val quiche: Map<Long, OfQuiche>,
    private val book: SendBook,
) {
    /** What is owed as [waiting] tells the bytes that wait in the queues that are not over. */
    private inline fun account(waiting: (MutableMap<Long, Long>) -> Unit): List<StreamAccount> {
        val left = HashMap<Long, Long>()
        val had = HashMap<Long, Long>()
        val rejected = HashMap<Long, Long>()
        waiting(left)
        // A queue's last word replaces what waited in it before.
        book.forEachDropped { if (it.from == DroppedFrom.Queue) left[it.stream.id] = 0L }
        book.forEachDropped {
            val id = it.stream.id
            left[id] = (left[id] ?: 0L) + it.left
            when (it.from) {
                DroppedFrom.Queue -> had[id] = maxOf(had[id] ?: 0L, it.taken)
                DroppedFrom.Rejected -> rejected[id] = (rejected[id] ?: 0L) + it.left
            }
        }
        val owed = ArrayList<StreamAccount>()
        for (id in (quiche.keys + left.keys).sorted()) {
            val counted = quiche[id]
            // quiche holds the stream no more and nobody cut it: all it had was acknowledged.
            val taken = counted?.written ?: maxOf((had[id] ?: 0L) - (rejected[id] ?: 0L), 0L)
            val acked = counted?.acked ?: taken
            val written = taken + (left[id] ?: 0L)
            if (acked < written || id in left) {
                owed += StreamAccount(QuicStreamId(id), written, (counted?.sent ?: taken).coerceIn(acked, written), acked)
            }
        }
        if (owed.isNotEmpty()) return owed
        return quiche.mapNotNull { (id, of) ->
            if (of.end == EndHeard.Unknown) StreamAccount(QuicStreamId(id), of.written, of.sent, of.acked) else null
        }
    }

    /** Once every queue is over: any thread. */
    fun list(): List<StreamAccount> = account {}

    companion object {
        /** Inside: what [table]'s streams owe now, those in their queues too. */
        fun now(table: StreamTable): List<StreamAccount> =
            of(table).account { left ->
                table.forEachEntry { if (it.waiting() > 0L) left[it.id.id] = it.waiting() }
            }

        /** Inside, at the end, with quiche still alive. Allocates once per connection. */
        fun of(table: StreamTable): UndeliveredStreams {
            val book = table.book
            val quiche = HashMap<Long, OfQuiche>()
            val end = if (table.io.dataUnacknowledged()) EndHeard.Unknown else EndHeard.Yes

            fun ask(
                id: QuicStreamId,
                end: EndHeard,
            ) {
                val taken = table.io.sendCount(id, STREAM_COUNT_WRITTEN)
                if (taken == NO_STREAM_COUNT || (taken == 0L && end == EndHeard.Yes)) return
                quiche[id.id] =
                    OfQuiche(taken, table.io.sendCount(id, STREAM_COUNT_SENT), table.io.sendCount(id, STREAM_COUNT_ACKED), end)
            }
            table.forEachEntry { ask(it.id, if (it.sent is Side.Finished) end else EndHeard.Yes) }
            book.forEachFinishing { ask(it, end) }
            book.forEachCounted { quiche[it.stream.id] = OfQuiche(it.written, it.sent, it.acked, EndHeard.Yes) }
            return UndeliveredStreams(quiche, book)
        }
    }
}
