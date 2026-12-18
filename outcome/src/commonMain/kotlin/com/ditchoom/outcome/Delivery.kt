package com.ditchoom.outcome

/**
 * Where a message stands on its way to the peer, in the words every protocol shares, coarse to fine:
 *
 * ```
 * Delivery
 * ├── Pending      { Queued, Sent }
 * ├── Delivered    { Acked, Completed }
 * └── Undelivered  { NotSent, SentNoAck, Refused }
 * ```
 *
 * These are the shared words only; none is sealed, because a sealed interface cannot be implemented from another module.
 * A protocol declares its own sealed type that implements the levels it really has, and only those leaves (TCP has no
 * [Delivered.Completed] and no [Undelivered.Refused]; WebSocket has no [Delivered.Acked]). A `when` over that type is
 * exhaustive at the coarse level (`is Pending`, `is Delivered`, `is Undelivered`) and at the fine level, and never lists
 * a case the protocol cannot report. Match on the protocol's type, not on [Delivery].
 *
 * ```
 * sealed interface TcpDelivery : Delivery {
 *     sealed interface Pending : TcpDelivery, Delivery.Pending
 *     data object Queued : Pending, Delivery.Pending.Queued
 *     ...
 * }
 * ```
 *
 * The words say how far the *same layer* of the peer has the message: [Delivered.Acked] is the peer's transport (or
 * protocol) taking it, not its application. If a layer cannot prove [Undelivered.NotSent], it says [Undelivered.SentNoAck].
 */
public interface Delivery {
    /** Still on its way: it is not known to have arrived or to have failed. */
    public interface Pending : Delivery {
        /** In our own queue; nothing has left the library. It can still be dropped (eviction, maximum age, a close). */
        public interface Queued : Pending

        /** The next layer took it (the system, a packet, the wire); the peer has not said it has it. */
        public interface Sent : Pending
    }

    /** The peer's same layer has it. */
    public interface Delivered : Delivery {
        /** The peer acknowledged it: TCP's kernel queue drained, a QUIC ACK, an MQTT PUBACK or PUBREC. */
        public interface Acked : Delivered

        /** The exchange after the acknowledgement is complete too: an MQTT QoS 2 PUBCOMP. */
        public interface Completed : Delivered
    }

    /** It did not arrive, or is not known to have. */
    public interface Undelivered : Delivery {
        /** It never left our library; safe to send again. */
        public interface NotSent : Undelivered

        /** It left, and may have arrived; sending it again may duplicate it. */
        public interface SentNoAck : Undelivered

        /** The peer answered that it will not take it. */
        public interface Refused : Undelivered {
            /** Why the peer refused it, as the protocol's own failure. */
            public val reason: Failure
        }
    }
}
