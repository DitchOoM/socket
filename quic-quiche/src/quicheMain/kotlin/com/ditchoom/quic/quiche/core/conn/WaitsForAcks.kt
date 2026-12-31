package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_OWED
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.time.WakeSink
import kotlinx.coroutines.Runnable

/** Something that is done once the peer acknowledged what one or more streams wrote, or at its deadline, whichever comes first. */
@Confined
internal sealed interface WaitForAcks

/**
 * A stream a cancelled block gave up while it still owed the peer bytes: it is reset ([reset] runs) once everything it wrote is
 * acknowledged (owner answer 5: a cancel is a reset, but after what was written was delivered). A stream that ended meanwhile is found
 * ended by [reset].
 */
@Confined
internal class ResetWhenAcked(
    private val stream: QuicStreamId,
    val deadline: Nanos,
    /** What the stream's callers queued: quiche must hold this much, all acknowledged, before the reset. */
    private val queued: Long,
    private val reset: Runnable,
) : WaitForAcks {
    /** Whether all of it is acknowledged. A stream quiche no longer holds owes nothing. */
    fun acknowledged(streams: StreamTable): Boolean {
        val written = streams.io.sendCount(stream, STREAM_COUNT_WRITTEN)
        if (written == NO_STREAM_COUNT) return true
        // Bytes still in the stream's own queue are not in quiche yet: they are written too, and not delivered.
        if (written < queued) return false
        val acked = streams.io.sendCount(stream, STREAM_COUNT_ACKED)
        return acked == NO_STREAM_COUNT || acked >= written
    }

    fun over() = reset.run()
}

/**
 * Finished streams whose end the peer has not acknowledged: [heard] is told, once, which of them still owed it when the wait was over,
 * none when all of them arrived.
 */
@Confined
internal class EndsAcked(
    streams: List<QuicStreamId>,
    val deadline: Nanos,
    private val heard: (List<QuicStreamId>) -> Unit,
) : WaitForAcks {
    /** Those not known to be acknowledged. What owes nothing never will again, so each turn asks quiche of one stream that still does. */
    private val left = ArrayList(streams)

    fun acknowledged(streams: StreamTable): Boolean {
        while (left.isNotEmpty() && !streams.owesItsEnd(left[left.lastIndex])) left.removeAt(left.lastIndex)
        return left.isEmpty()
    }

    fun over(streams: StreamTable) = heard(left.filter { streams.owesItsEnd(it) })

    /** A finish that waits in the stream's queue, or that its handler is about to ask for, is owed as one in quiche is. */
    private fun StreamTable.owesItsEnd(stream: QuicStreamId): Boolean {
        val entry = entryOf(stream)
        if (isEntry(entry) && entry.sent !is Side.Ended) return true
        val owed = io.sendCount(stream, STREAM_COUNT_OWED)
        return owed != NO_STREAM_COUNT && owed != 0L
    }
}

/** What a connection does once the peer acknowledged something. Inside the connection only; with none, a turn looks at one field. */
@Confined
internal class WaitsForAcks {
    private val waiting = ArrayList<WaitForAcks>()

    fun isEmpty(): Boolean = waiting.isEmpty()

    fun add(one: WaitForAcks) {
        waiting.add(one)
    }

    /** Ends each wait whose bytes are acknowledged, or whose deadline is [now] or past; the others go on. */
    fun due(
        now: Nanos,
        streams: StreamTable,
    ) {
        var i = 0
        while (i < waiting.size) {
            val one = waiting[i]
            val acknowledged =
                when (one) {
                    is ResetWhenAcked -> one.acknowledged(streams)
                    is EndsAcked -> one.acknowledged(streams)
                }
            if (acknowledged || now.value >= deadlineOf(one).value) {
                waiting.removeAt(i)
                when (one) {
                    is ResetWhenAcked -> one.over()
                    is EndsAcked -> one.over(streams)
                }
            } else {
                i++
            }
        }
    }

    private fun deadlineOf(one: WaitForAcks): Nanos =
        when (one) {
            is ResetWhenAcked -> one.deadline
            is EndsAcked -> one.deadline
        }

    /** The earliest deadline of a wait that goes on. */
    fun offerWake(sink: WakeSink) {
        // Indexed, and nothing at all when empty: this runs on every rearm, once per turn.
        var i = 0
        while (i < waiting.size) {
            sink.offer(deadlineOf(waiting[i]))
            i++
        }
    }
}
