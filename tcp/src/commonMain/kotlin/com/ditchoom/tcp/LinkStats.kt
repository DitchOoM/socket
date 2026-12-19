package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.transport.Counted
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkTotals

/**
 * What one read of a connection's counters answered ([TcpConnection.stats]): a value pulled when asked, from any thread, never
 * pushed. The counts are the ones an [Ended] carries as its [LinkTotals]; a connection keeps them only while an observer
 * watches it, so one nobody watches answers [NotCounted] and pays nothing.
 */
sealed interface LinkStats {
    /**
     * The counters at the moment of the read; after the connection ended, its final ones. Bytes are what the application read
     * and handed over (after TLS, not wire bytes); [reads] and [writes] are the operations that moved them.
     */
    class Counted
        @InternalSocketApi
        constructor(
            /** Bytes read from the peer. The same count as [LinkTotals.bytesIn]. */
            val bytesIn: ByteCount,
            /** Bytes handed to the peer. The same count as [LinkTotals.bytesOut]. */
            val bytesOut: ByteCount,
            /** Reads that delivered bytes. */
            val reads: Long,
            /** Sends that handed bytes over. */
            val writes: Long,
        ) : LinkStats {
            override fun equals(other: Any?): Boolean =
                other is Counted && other.bytesIn == bytesIn && other.bytesOut == bytesOut && other.reads == reads && other.writes == writes

            override fun hashCode(): Int =
                ((31 * bytesIn.hashCode() + bytesOut.hashCode()) * 31 + reads.hashCode()) * 31 + writes.hashCode()

            override fun toString(): String = "in=${bytesIn.inWholeBytes} B/$reads reads out=${bytesOut.inWholeBytes} B/$writes writes"
        }

    /** No observer watches this connection, so it counted nothing: not zero bytes, but no answer. */
    data object NotCounted : LinkStats
}
