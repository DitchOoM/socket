@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.outcome.Delivery
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group
import com.ditchoom.outcome.Value

/**
 * Where an HTTP/3 request stands when its connection ends, in the shared [Delivery] words. A request has no peer refusal at
 * this layer (a refused one is reset with `H3_REQUEST_REJECTED`, which the request's own read says) and no `Acked`: the peer's
 * QUIC acknowledging bytes says nothing of its application having acted on the request.
 */
sealed interface Http3RequestDelivery : Delivery {
    /** [NotSent] or [SentNoAck]. */
    sealed interface Undelivered :
        Http3RequestDelivery,
        Delivery.Undelivered

    /** No byte of the request went out (or the peer's GOAWAY names it unprocessed): safe to send again, also if it is not idempotent. */
    data object NotSent : Undelivered, Delivery.Undelivered.NotSent

    /** The request started to reach the peer and its end is unknown: the peer may have acted on it. */
    data object SentNoAck : Undelivered, Delivery.Undelivered.SentNoAck
}

/** One request that had not ended when its connection did: its stream, and where it stood. */
sealed interface Http3RequestUnfinished {
    /** The request's stream. */
    val streamId: QuicStreamId

    /** The word for the request as a whole. */
    val delivery: Http3RequestDelivery.Undelivered

    /** No byte of the request went out: it is safe to send again. */
    @Value
    class NotSent(
        override val streamId: QuicStreamId,
    ) : Http3RequestUnfinished {
        override val delivery: Http3RequestDelivery.Undelivered get() = Http3RequestDelivery.NotSent
    }

    /** The request started to reach the peer and had no end: the peer may have acted on it. */
    @Value
    class SentNoAck(
        override val streamId: QuicStreamId,
    ) : Http3RequestUnfinished {
        override val delivery: Http3RequestDelivery.Undelivered get() = Http3RequestDelivery.SentNoAck
    }
}

/**
 * One HTTP/3 connection that ended with requests unfinished (the [Unfinished] of `Http3Connection.close(how)` and of an owner's
 * `shutdown`, beside the connection's own `QuicUnfinished`): the [requests] that were in flight, oldest first. [why] says
 * what cut them short. A connection whose requests all ended is not listed.
 */
class Http3Unfinished internal constructor(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val requests: List<Http3RequestUnfinished>,
) : Unfinished {
    override fun describe(out: FactWriter) {
        for (request in requests) {
            val word =
                when (request) {
                    is Http3RequestUnfinished.NotSent -> "NotSent"
                    is Http3RequestUnfinished.SentNoAck -> "SentNoAck"
                }
            out.group("request${request.streamId.id}", Shown(word)) { put("stream", request.streamId.id) }
        }
    }

    override fun toString(): String = "Http3Unfinished($at, $why, requests=${requests.size})"
}
