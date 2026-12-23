@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group

/**
 * What one stream's sending side still owed the peer when its connection ended, in the stream's own delivery words
 * ([QuicStreamDelivery]): [notSent] bytes never left in a packet (safe to send again on another stream), [sentNoAck] bytes
 * went out and no ACK covers them (the peer may have them), and [acked] bytes the peer's QUIC acknowledged (kept whole
 * across a reset). [acked] counts the contiguous prefix the peer acknowledged: bytes acknowledged out of order after a gap
 * are in [sentNoAck], never in [acked]. A stream with nothing owed is not listed. One listed with every byte in [acked] was finished,
 * and that end is not known to have reached the peer. A stream that was reset, or that the peer stopped, is listed with the bytes it lost.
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
 *
 * [streams] covers every stream open at the end, and streams cut before it: one the application reset, or the peer stopped, is
 * listed too when not all of its bytes were acknowledged by then. Of those cut before the end the latest 256 are kept. The bytes of a
 * write that was refused because the close came while it was under way may be listed as [QuicStreamUnfinished.notSent]. So a list with entries does not by
 * itself say that the end lost something: an application that resets streams on purpose looks at which streams are in it. [why] is
 * the end's, not each stream's.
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
