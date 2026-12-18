package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.STREAM_COUNT_ACKED
import com.ditchoom.quic.quiche.STREAM_COUNT_SENT
import com.ditchoom.quic.quiche.STREAM_COUNT_WRITTEN
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable

/**
 * The streams whose send side still owed the peer bytes when the connection ended, read once from quiche's counts, which
 * survive a reset of the stream: per stream the bytes written, put in a packet and acknowledged. A stream that carried
 * nothing unacknowledged is not listed, and a connection that left none holds [None], one shared object. Built once
 * inside at the end; any thread reads.
 */
@Published
internal class UndeliveredStreams private constructor(
    private val streams: LongArray,
    private val written: LongArray,
    private val sent: LongArray,
    private val acked: LongArray,
) {
    val size: Int get() = streams.size

    fun stream(index: Int): QuicStreamId = QuicStreamId(streams[index])

    fun written(index: Int): Long = written[index]

    fun sent(index: Int): Long = sent[index]

    fun acked(index: Int): Long = acked[index]

    companion object {
        val None = UndeliveredStreams(LongArray(0), LongArray(0), LongArray(0), LongArray(0))

        /** What [table]'s streams left undelivered, read through [io]. Allocates a small builder once, at the end of the connection. */
        fun of(
            table: StreamTable,
            io: StreamIo,
        ): UndeliveredStreams {
            val found = Builder()
            table.forEachEntry { entry ->
                val written = io.sendCount(entry.id, STREAM_COUNT_WRITTEN)
                if (written > 0L) {
                    val acked = io.sendCount(entry.id, STREAM_COUNT_ACKED)
                    if (acked != NO_STREAM_COUNT && acked < written) {
                        val sent = io.sendCount(entry.id, STREAM_COUNT_SENT)
                        found.add(entry.id.id, written, sent.coerceIn(acked, written), acked)
                    }
                }
            }
            return if (found.isEmpty()) None else found.build()
        }
    }

    private class Builder {
        private val ids = ArrayList<Long>(0)
        private val written = ArrayList<Long>()
        private val sent = ArrayList<Long>()
        private val acked = ArrayList<Long>()

        fun add(
            id: Long,
            written: Long,
            sent: Long,
            acked: Long,
        ) {
            ids.add(id)
            this.written.add(written)
            this.sent.add(sent)
            this.acked.add(acked)
        }

        fun isEmpty() = ids.isEmpty()

        fun build() = UndeliveredStreams(ids.toLongArray(), written.toLongArray(), sent.toLongArray(), acked.toLongArray())
    }
}
