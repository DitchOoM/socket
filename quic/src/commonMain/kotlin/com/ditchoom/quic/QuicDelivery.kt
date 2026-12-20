package com.ditchoom.quic

/**
 * Where a QUIC stream's bytes stand, in the words every protocol shares (see `Delivery`). A stream has no peer refusal at this layer (a
 * STOP_SENDING ends the direction and leaves [SentNoAck] or [NotSent]) and no `Completed`.
 *
 * [Acked] is the peer's QUIC acknowledging the bytes (an ACK frame), not its application reading them.
 */
sealed interface QuicStreamDelivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending : QuicStreamDelivery

    /** [Acked]. */
    sealed interface Delivered : QuicStreamDelivery

    /** [NotSent] or [SentNoAck]. */
    sealed interface Undelivered : QuicStreamDelivery

    /** In quiche's send buffer, in no packet yet. */
    data object Queued : Pending

    /** In a packet. */
    data object Sent : Pending

    /** An ACK frame covers it. */
    data object Acked : Delivered

    /** Never in a packet; safe to send again on another stream. */
    data object NotSent : Undelivered

    /** In a packet, never acknowledged. */
    data object SentNoAck : Undelivered
}

/**
 * Where an RFC 9221 datagram stands, in the words every protocol shares (see `Delivery`). A datagram is never retransmitted and has no
 * acknowledgement the application sees: it ends [Sent] at best, so there is no `Acked`, no `Completed`, no `Refused`.
 */
sealed interface QuicDatagramDelivery {
    /** [Queued] or [Sent]. */
    sealed interface Pending : QuicDatagramDelivery

    /** [NotSent]; a datagram that left cannot be told apart from one that arrived. */
    sealed interface Undelivered : QuicDatagramDelivery

    /** In our queue; [DatagramOverflow.EvictOldest] and [DatagramMaxAge] can still drop it. */
    data object Queued : Pending

    /** In a packet. */
    data object Sent : Pending

    /** Dropped before any packet. */
    data object NotSent : Undelivered
}
