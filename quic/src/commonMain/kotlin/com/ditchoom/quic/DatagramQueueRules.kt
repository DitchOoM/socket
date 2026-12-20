package com.ditchoom.quic

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/** What a send queue at its high-water mark does with one more datagram. */
sealed interface DatagramOverflow {
    /** The new datagram is answered `Dropped.Full`; those queued stay. */
    data object RefuseNew : DatagramOverflow

    /**
     * The oldest queued datagram not yet being handed to the network is dropped, and counted: the send succeeds. Sends
     * from several threads at once can still be answered `Dropped.Full` when they hold every place
     * between them.
     */
    data object EvictOldest : DatagramOverflow
}

/** How long a queued datagram stays worth delivering. */
sealed interface DatagramMaxAge {
    /** A queued datagram waits as long as its queue holds it. */
    data object Unbounded : DatagramMaxAge

    /**
     * A datagram queued for longer than [age] is dropped, and counted, when it reaches the head of its queue. Outgoing,
     * the few datagrams already handed to the QUIC stack for its next packets are past that check; incoming, a datagram
     * a waiting receive takes as it arrives is never old. [age] must be positive.
     */
    @Value
    class Within(
        val age: Duration,
    ) : DatagramMaxAge
}
