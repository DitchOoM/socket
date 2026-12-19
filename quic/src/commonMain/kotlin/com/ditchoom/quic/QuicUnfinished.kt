@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group
import com.ditchoom.transport.Unfinished
import com.ditchoom.transport.UnfinishedWhy

/**
 * What one stream's sending side still owed the peer when its connection ended, in the stream's own delivery words
 * ([QuicStreamDelivery]): [notSent] bytes never left in a packet (safe to send again on another stream), [sentNoAck] bytes
 * went out and no ACK covers them (the peer may have them), and [acked] bytes the peer's QUIC acknowledged (kept whole
 * across a reset). [acked] counts the contiguous prefix the peer acknowledged: bytes acknowledged out of order after a gap
 * are in [sentNoAck], never in [acked]. A stream with nothing owed is not listed.
 */
class QuicStreamUnfinished(
    val id: QuicStreamId,
    val notSent: ByteCount,
    val sentNoAck: ByteCount,
    val acked: ByteCount,
) {
    /** The word for the stream as a whole: [QuicStreamDelivery.SentNoAck] when anything may have arrived, else [QuicStreamDelivery.NotSent]. */
    val delivery: QuicStreamDelivery.Undelivered
        get() = if (sentNoAck.inWholeBytes > 0L || acked.inWholeBytes > 0L) QuicStreamDelivery.SentNoAck else QuicStreamDelivery.NotSent

    /** One group per stream, in the words of [QuicStreamUnfinished]'s counts. */
    fun describe(out: FactWriter) {
        out.group("stream${id.id}", Shown("QuicStream")) {
            put("notSent", notSent)
            put("sentNoAck", sentNoAck)
            put("acked", acked)
        }
    }

    override fun toString(): String = "QuicStreamUnfinished($id, notSent=$notSent, sentNoAck=$sentNoAck, acked=$acked)"
}

/**
 * One QUIC connection that ended with something missing (the [Unfinished] of `QuicConnection.close(how)` and of an owner's
 * `shutdown`): the [streams] that still owed the peer bytes, and the [datagramsNotSent] that never left (a datagram that
 * left has no ack and is never listed). [why] says what cut it short.
 */
class QuicUnfinished
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        override val why: UnfinishedWhy,
        val streams: List<QuicStreamUnfinished>,
        val datagramsNotSent: Int,
    ) : Unfinished {
        override fun describe(out: FactWriter) {
            streams.forEach { it.describe(out) }
            out.put("datagramsNotSent", datagramsNotSent)
        }

        override fun toString(): String = "QuicUnfinished($at, $why, streams=${streams.size}, datagramsNotSent=$datagramsNotSent)"
    }
