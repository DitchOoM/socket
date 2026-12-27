package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi

/**
 * Where a WebTransport stream's bytes stand, in the words every protocol shares (see `Delivery`): as a QUIC stream, since the stream is one.
 * [Acked] is the peer's QUIC acknowledging the bytes, not its application reading them.
 */
@ExperimentalIoApi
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
