package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.quiche.core.life.ConnEnd

/**
 * What the core's datagram queue answered to one offer, in the detail the core's own tests read: the public answer
 * ([com.ditchoom.io.datagram.DatagramSend]) is this, folded to the four reasons a caller can act on.
 */
internal sealed interface DatagramAnswer {
    /** In the send queue, not yet on the wire. */
    data object Queued : DatagramAnswer

    /** Nothing was queued. */
    sealed interface NotQueued : DatagramAnswer

    /** The send queue had no place: wait with [awaitRoom] or drop the datagram. One per channel. */
    class QueueFull(
        private val room: suspend () -> Unit,
    ) : NotQueued {
        suspend fun awaitRoom() = room()
    }

    /** The datagram needs [neededBytes], more than the [maxBytes] one carries now. */
    @Value
    class TooLarge(
        val neededBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : NotQueued

    /** Datagrams are off on this endpoint, or the peer did not advertise them. */
    data object NotNegotiated : NotQueued

    /** The datagram flow's owner closed it. */
    data object FlowClosed : NotQueued

    /** The connection passed its close point with [end]: nothing more is sent, datagrams included. */
    class ClosePassed(
        val end: ConnEnd,
    ) : NotQueued

    /** The connection ended with [end]. */
    @Value
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : NotQueued
}
