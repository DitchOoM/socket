package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.stream.StreamKind
import com.ditchoom.socket.quic.core.stream.kindOf

/**
 * A connection's streams in the core's own shapes: an open of a bidirectional stream gives both halves, an open of a
 * unidirectional one only a [SendHalf], and a stream the peer opened is [IncomingStream] by its kind.
 */
internal class ConnectionHalves(
    private val connection: CoreConnection,
    private val edge: EdgeState,
    private val readPolicy: ReadPolicy,
    private val writePolicy: WritePolicy,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) {
    suspend fun openBidirectional(): BidiStream = both(connection.open(StreamKind.Bidirectional))

    suspend fun openSendOnly(): SendHalf = SendHalf(connection, connection.open(StreamKind.Unidirectional), writePolicy)

    /** Both halves of the bidirectional stream [id], which this side opened. */
    fun openedBoth(id: QuicStreamId): BidiStream = both(id)

    /** The sending half of the unidirectional stream [id], which this side opened. */
    fun openedSendOnly(id: QuicStreamId): SendHalf = SendHalf(connection, id, writePolicy)

    /** The next stream the peer opened, of either kind. */
    suspend fun accept(): IncomingStream = incomingOf(edge.incoming.receiveAny())

    /** The next bidirectional stream the peer opened; a unidirectional one is left for [acceptReceiveOnly]. */
    suspend fun acceptBidirectional(): IncomingStream.Bidirectional = bidirectional(edge.incoming.bidirectional.receive())

    /** The next stream the peer opened to send only; a bidirectional one is left for [acceptBidirectional]. */
    suspend fun acceptReceiveOnly(): IncomingStream.ReceiveOnly = receiveOnly(edge.incoming.unidirectional.receive())

    fun incomingOf(peer: PeerStream): IncomingStream =
        when (kindOf(QuicStreamId(peer.id))) {
            StreamKind.Bidirectional -> bidirectional(peer)
            StreamKind.Unidirectional -> receiveOnly(peer)
        }

    private fun bidirectional(peer: PeerStream) = IncomingStream.Bidirectional(both(QuicStreamId(peer.id)), peer.arrival)

    private fun receiveOnly(peer: PeerStream) =
        IncomingStream.ReceiveOnly(ReceiveHalf(connection, QuicStreamId(peer.id), readPolicy, maxFrameBytes), peer.arrival)

    private fun both(id: QuicStreamId) =
        BidiStream(SendHalf(connection, id, writePolicy), ReceiveHalf(connection, id, readPolicy, maxFrameBytes))
}
