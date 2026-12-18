package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.time.WakeSink
import kotlinx.coroutines.Runnable

/**
 * The streams a cancelled block gave up while they still owed the peer bytes: each is reset (its [Runnable] runs) once
 * everything it wrote is acknowledged, or at its deadline, whichever comes first (owner answer 5: a cancel is a reset, but
 * after what was written was delivered). Inside the connection only. A connection with none holds nothing, and a turn
 * with none looks at one field.
 */
@Confined
internal class ResetsAfterAck {
    private class Waiting(
        val stream: QuicStreamId,
        val deadline: Nanos,
        /** What the stream's callers queued: quiche must hold this much, all acknowledged, before the reset. */
        val queued: Long,
        val reset: Runnable,
    )

    private val waiting = ArrayList<Waiting>()

    fun isEmpty(): Boolean = waiting.isEmpty()

    /** [reset] runs for [stream] once the [queued] bytes its callers queued are acknowledged, or at [deadline]. */
    fun add(
        stream: QuicStreamId,
        deadline: Nanos,
        queued: Long,
        reset: Runnable,
    ) {
        waiting.add(Waiting(stream, deadline, queued, reset))
    }

    /**
     * Runs the reset of each stream whose bytes are acknowledged, or whose deadline is [now] or past; the others wait. A
     * stream quiche no longer holds carried nothing unacknowledged: its reset runs at once, and finds it ended.
     */
    fun due(
        now: Nanos,
        io: StreamIo,
    ) {
        var i = 0
        while (i < waiting.size) {
            val one = waiting[i]
            if (delivered(io, one.stream, one.queued) || now.value >= one.deadline.value) {
                waiting.removeAt(i)
                one.reset.run()
            } else {
                i++
            }
        }
    }

    private fun delivered(
        io: StreamIo,
        stream: QuicStreamId,
        queued: Long,
    ): Boolean {
        val written = io.sendCount(stream, STREAM_COUNT_WRITTEN)
        if (written == NO_STREAM_COUNT) return true
        // Bytes still in the stream's own queue are not in quiche yet: they are written too, and not delivered.
        if (written < queued) return false
        val acked = io.sendCount(stream, STREAM_COUNT_ACKED)
        return acked == NO_STREAM_COUNT || acked >= written
    }

    /** The earliest deadline of a stream still waiting. */
    fun offerWake(sink: WakeSink) {
        // Indexed, and nothing at all when empty: this runs on every rearm, once per turn.
        var i = 0
        while (i < waiting.size) {
            sink.offer(waiting[i].deadline)
            i++
        }
    }
}
