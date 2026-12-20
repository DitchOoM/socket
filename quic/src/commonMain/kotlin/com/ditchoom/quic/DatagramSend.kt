package com.ditchoom.quic

import com.ditchoom.outcome.Delivery
import kotlin.time.Duration
import com.ditchoom.outcome.Value

/**
 * What one RFC 9221 datagram send came to: [Queued], or a reason grouped by what to do next ([Gone], [NotNow],
 * [NeverThis]). No outcome is an exception: a send returns at once with one of these. [Queued] and a channel's
 * [NotNow.QueueFull] are made once, so a sender told again and again that the queue is full allocates nothing.
 *
 * ```
 * when (val r = datagrams.send(frame)) {
 *     DatagramSend.Queued -> Unit
 *     is NotNow.QueueFull -> r.awaitRoom()             // or drop the frame and move on
 *     is NeverThis.TooLarge -> split(frame, r.maxBytes)
 *     is Gone -> stop(r)                               // NotNegotiated, or ConnectionEnded(end)
 * }
 * ```
 */
sealed interface DatagramSend : Delivery {
    /**
     * The datagram is in our queue, not yet on the wire: [DatagramOverflow.EvictOldest] and [DatagramMaxAge] can still
     * drop it. A datagram is never retransmitted: it may still be lost on the way.
     */
    data object Queued : DatagramSend, Delivery.Pending.Queued

    /** Nothing was queued: [Gone.NotNegotiated], [Gone.ConnectionEnded], [NotNow.QueueFull] or [NeverThis.TooLarge]. */
    sealed interface NotSent :
        DatagramSend,
        Delivery.Undelivered.NotSent
}

/** How a channel waits for room in its send queue; what [NotNow.QueueFull.awaitRoom] calls. */
@InternalQuicApi
fun interface DatagramRoomWait {
    suspend fun awaitRoom()
}

/** What a send queue at its high-water mark does with one more datagram. */
sealed interface DatagramOverflow {
    /** The new datagram is refused with [NotNow.QueueFull]; those queued stay. */
    data object RefuseNew : DatagramOverflow

    /**
     * The oldest queued datagram not yet being handed to the network is dropped, and counted: the send succeeds. Sends
     * from several threads at once can still be told [NotNow.QueueFull] when they hold every place
     * between them; [NotNow.QueueFull] says when.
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
