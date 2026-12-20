package com.ditchoom.outcome

/**
 * Where a message stands on its way to the peer, in the words every protocol shares, coarse to fine. The set is closed:
 * every case is declared here, so a `when` over a [Delivery] is exhaustive.
 *
 * ```
 * Delivery
 * ├── Pending      { Queued, Sent }
 * ├── Delivered    { Acked, Completed }
 * └── Undelivered  { NotSent, SentNoAck, Refused }
 * ```
 *
 * A protocol that has fewer words (TCP has no [Delivered.Completed] and no [Undelivered.Refused]; WebSocket has no
 * [Delivered.Acked]) declares its own sealed type with only the cases it can report. That type does not extend [Delivery],
 * because a sealed interface cannot be implemented from another module; the types are separate per layer, so a TCP ack never
 * makes an MQTT message `Acked`. What a failure carries is [DeliveryAtFailure], the three words that survive a failure.
 *
 * The words say how far the *same layer* of the peer has the message: [Delivered.Acked] is the peer's transport (or
 * protocol) taking it, not its application. If a layer cannot prove [Undelivered.NotSent], it says [Undelivered.SentNoAck].
 */
public sealed interface Delivery {
    /** Still on its way: it is not known to have arrived or to have failed. */
    public sealed interface Pending : Delivery {
        /** In our own queue; nothing has left the library. It can still be dropped (eviction, maximum age, a close). */
        public object Queued : Pending {
            override fun toString(): String = "Delivery.Pending.Queued"
        }

        /** The next layer took it (the system, a packet, the wire); the peer has not said it has it. */
        public object Sent : Pending {
            override fun toString(): String = "Delivery.Pending.Sent"
        }
    }

    /** The peer's same layer has it. */
    public sealed interface Delivered : Delivery {
        /** The peer acknowledged it: TCP's kernel queue drained, a QUIC ACK, an MQTT PUBACK or PUBREC. */
        public object Acked : Delivered, DeliveryAtFailure {
            override fun toString(): String = "Delivery.Delivered.Acked"
        }

        /** The exchange after the acknowledgement is complete too: an MQTT QoS 2 PUBCOMP. */
        public object Completed : Delivered {
            override fun toString(): String = "Delivery.Delivered.Completed"
        }
    }

    /** It did not arrive, or is not known to have. */
    public sealed interface Undelivered : Delivery {
        /** It never left our library; safe to send again. */
        public object NotSent : Undelivered, DeliveryAtFailure {
            override fun toString(): String = "Delivery.Undelivered.NotSent"
        }

        /** It left, and may have arrived; sending it again may duplicate it. */
        public object SentNoAck : Undelivered, DeliveryAtFailure {
            override fun toString(): String = "Delivery.Undelivered.SentNoAck"
        }

        /** The peer answered that it will not take it; [reason] is why, as the protocol's own failure. */
        @Value
        public class Refused(
            public val reason: Failure,
        ) : Undelivered
    }
}
