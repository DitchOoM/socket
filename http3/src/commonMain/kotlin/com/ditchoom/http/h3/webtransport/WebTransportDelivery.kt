package com.ditchoom.http.h3.webtransport

/**
 * Where a WebTransport stream's bytes stand, in the words every protocol shares (see `Delivery`): as a QUIC stream, since the stream is one.
 * [Acked] is the peer's QUIC acknowledging the bytes, not its application reading them.
 */
sealed interface WebTransportStreamDelivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending : WebTransportStreamDelivery

    /** [Acked]. */
    sealed interface Delivered : WebTransportStreamDelivery

    /** [NotSent] or [SentNoAck]. */
    sealed interface Undelivered : WebTransportStreamDelivery

    /** In the send buffer, in no packet yet. */
    data object Queued : Pending

    /** In a packet. */
    data object Sent : Pending

    /** An ACK frame covers it. */
    data object Acked : Delivered

    /** Never in a packet. */
    data object NotSent : Undelivered

    /** In a packet, never acknowledged. */
    data object SentNoAck : Undelivered
}

/** Where a WebTransport datagram stands: as a QUIC datagram, so no `Acked`, `Completed` or `Refused`. */
sealed interface WebTransportDatagramSendDelivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending : WebTransportDatagramSendDelivery

    /** [NotSent]. */
    sealed interface Undelivered : WebTransportDatagramSendDelivery

    /** In our queue; it can still be dropped. */
    data object Queued : Pending

    /** In a packet. */
    data object Sent : Pending

    /** Dropped before any packet. */
    data object NotSent : Undelivered
}
