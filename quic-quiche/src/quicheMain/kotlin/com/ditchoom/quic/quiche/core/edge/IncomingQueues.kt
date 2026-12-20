package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.core.stream.kindOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.merge

/**
 * The streams the peer opened that nobody accepted yet, oldest first, in a queue per kind: an acceptor of one kind
 * never takes, or waits behind, a stream of the other.
 */
@Published
internal class IncomingQueues {
    val bidirectional = Channel<PeerStream>(Channel.UNLIMITED)
    val unidirectional = Channel<PeerStream>(Channel.UNLIMITED)

    /** Raised after each offer, so an acceptor of either kind parks on one channel, not a select over two. */
    internal val arrived = Channel<Unit>(Channel.CONFLATED)

    /** Inside: the peer opened the stream [peer] names. */
    fun offer(peer: PeerStream) {
        when (kindOf(QuicStreamId(peer.id))) {
            StreamKind.Bidirectional -> bidirectional.trySend(peer)
            StreamKind.Unidirectional -> unidirectional.trySend(peer)
        }
        arrived.trySend(Unit)
    }

    /**
     * The next stream of either kind, whichever is there first. Inline, so the acceptor parks in its own suspend frame:
     * the channel then reuses the parked continuation it made for the acceptor's last wait.
     */
    suspend inline fun receiveAny(): PeerStream {
        while (true) {
            bidirectional.tryReceive().getOrNull()?.let { return it }
            unidirectional.tryReceive().getOrNull()?.let { return it }
            // A stream offered after the two tries left the signal raised, so this does not miss it.
            arrived.receive()
        }
    }

    /** The next stream of the kinds [handled] names: of one kind, that kind's queue; of both, whichever is there first. Inline, as [receiveAny] is. */
    suspend inline fun receive(handled: Handled): PeerStream =
        when (handled) {
            Handled.Bidirectional -> bidirectional.receive()
            Handled.Unidirectional -> unidirectional.receive()
            Handled.Both -> receiveAny()
        }

    /** Every stream of either kind, as each arrives; it ends when the connection ends. */
    fun all(): Flow<PeerStream> = merge(bidirectional.consumeAsFlow(), unidirectional.consumeAsFlow())

    /** The connection ended: a parked accept and every later one fail with [cause]. */
    fun close(cause: Throwable) {
        bidirectional.close(cause)
        unidirectional.close(cause)
        arrived.close(cause)
    }
}
