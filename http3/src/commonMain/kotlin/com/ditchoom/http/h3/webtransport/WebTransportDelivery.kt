package com.ditchoom.http.h3.webtransport

import com.ditchoom.outcome.Delivery

/**
 * Where a WebTransport stream's bytes stand, in the shared [Delivery] words: as a QUIC stream, since the stream is one.
 * [Acked] is the peer's QUIC acknowledging the bytes, not its application reading them.
 */
sealed interface WebTransportStreamDelivery : Delivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending :
        WebTransportStreamDelivery,
        Delivery.Pending

    /** [Acked]. */
    sealed interface Delivered :
        WebTransportStreamDelivery,
        Delivery.Delivered

    /** [NotSent] or [SentNoAck]. */
    sealed interface Undelivered :
        WebTransportStreamDelivery,
        Delivery.Undelivered

    /** In the send buffer, in no packet yet. */
    data object Queued : Pending, Delivery.Pending.Queued

    /** In a packet. */
    data object Sent : Pending, Delivery.Pending.Sent

    /** An ACK frame covers it. */
    data object Acked : Delivered, Delivery.Delivered.Acked

    /** Never in a packet. */
    data object NotSent : Undelivered, Delivery.Undelivered.NotSent

    /** In a packet, never acknowledged. */
    data object SentNoAck : Undelivered, Delivery.Undelivered.SentNoAck
}

/** Where a WebTransport datagram stands: as a QUIC datagram, so no `Acked`, `Completed` or `Refused`. */
sealed interface WebTransportDatagramSendDelivery : Delivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending :
        WebTransportDatagramSendDelivery,
        Delivery.Pending

    /** [NotSent]. */
    sealed interface Undelivered :
        WebTransportDatagramSendDelivery,
        Delivery.Undelivered

    /** In our queue; it can still be dropped. */
    data object Queued : Pending, Delivery.Pending.Queued

    /** In a packet. */
    data object Sent : Pending, Delivery.Pending.Sent

    /** Dropped before any packet. */
    data object NotSent : Undelivered, Delivery.Undelivered.NotSent
}
