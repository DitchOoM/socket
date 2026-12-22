package com.ditchoom.api.proto

/** How a lane carries the messages a sender offers, for a lane of messages [M]. */
sealed interface SendBuffer<in M> {
    /** A lane that hands each message to the peer as it is offered, and waits for the room. */
    data object Rendezvous : SendBuffer<Any>

    /** A lane that stops taking messages once [bytes] of them are waiting. */
    data class Bounded(
        val bytes: Long,
    ) : SendBuffer<Any>

    /** A lane that keeps only the newest message, for messages the carrier sends as datagrams. */
    data object LatestWins : SendBuffer<Datagram>
}
