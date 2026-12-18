package com.ditchoom.quic

import com.ditchoom.outcome.Delivery

/**
 * Where a QUIC stream's bytes stand, in the shared [Delivery] words. A stream has no peer refusal at this layer (a
 * STOP_SENDING ends the direction and leaves [SentNoAck] or [NotSent]) and no `Completed`.
 *
 * [Acked] is the peer's QUIC acknowledging the bytes (an ACK frame), not its application reading them.
 */
sealed interface QuicStreamDelivery : Delivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending :
        QuicStreamDelivery,
        Delivery.Pending

    /** [Acked]. */
    sealed interface Delivered :
        QuicStreamDelivery,
        Delivery.Delivered

    /** [NotSent] or [SentNoAck]. */
    sealed interface Undelivered :
        QuicStreamDelivery,
        Delivery.Undelivered

    /** In quiche's send buffer, in no packet yet. */
    data object Queued : Pending, Delivery.Pending.Queued

    /** In a packet. */
    data object Sent : Pending, Delivery.Pending.Sent

    /** An ACK frame covers it. */
    data object Acked : Delivered, Delivery.Delivered.Acked

    /** Never in a packet; safe to send again on another stream. */
    data object NotSent : Undelivered, Delivery.Undelivered.NotSent

    /** In a packet, never acknowledged. */
    data object SentNoAck : Undelivered, Delivery.Undelivered.SentNoAck
}

/**
 * Where an RFC 9221 datagram stands, in the shared [Delivery] words. A datagram is never retransmitted and has no
 * acknowledgement the application sees: it ends [Sent] at best, so there is no `Acked`, no `Completed`, no `Refused`.
 */
sealed interface QuicDatagramDelivery : Delivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending :
        QuicDatagramDelivery,
        Delivery.Pending

    /** [NotSent]; a datagram that left cannot be told apart from one that arrived. */
    sealed interface Undelivered :
        QuicDatagramDelivery,
        Delivery.Undelivered

    /** In our queue; [DatagramOverflow.EvictOldest] and [DatagramMaxAge] can still drop it. */
    data object Queued : Pending, Delivery.Pending.Queued

    /** In a packet. */
    data object Sent : Pending, Delivery.Pending.Sent

    /** Dropped before any packet. */
    data object NotSent : Undelivered, Delivery.Undelivered.NotSent
}
