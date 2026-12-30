package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.StreamKind
import com.ditchoom.quic.quiche.core.stream.kindOf
import kotlin.time.Duration

/**
 * A connection's streams in the core's own shapes: an open of a bidirectional stream gives both halves, an open of a
 * unidirectional one only a [SendHalf], and a stream the peer opened is [IncomingStream] by its kind.
 */
internal class ConnectionHalves(
    private val connection: CoreConnection,
    private val edge: EdgeState,
    private val readPolicy: Deadline,
    private val maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
) {
    suspend fun openBidirectional(wait: Duration = Duration.INFINITE): BidiStream = both(connection.open(StreamKind.Bidirectional, wait))

    suspend fun openSendOnly(wait: Duration = Duration.INFINITE): SendHalf =
        SendHalf(connection, connection.open(StreamKind.Unidirectional, wait))

    /** The sending half of the bidirectional stream [id], which this side opened. */
    fun openedSend(id: QuicStreamId): SendHalf = SendHalf(connection, id)

    /** The receiving half of the bidirectional stream [id], which this side opened. */
    fun openedReceive(id: QuicStreamId): ReceiveHalf = ReceiveHalf(connection, id, readPolicy, maxFrameBytes)

    /** The sending half of the unidirectional stream [id], which this side opened. */
    fun openedSendOnly(id: QuicStreamId): SendHalf = SendHalf(connection, id)

    /** The next stream the peer opened, of either kind. */
    suspend fun accept(): IncomingStream = incomingOf(edge.accepting { edge.incoming.receiveAny() })

    /** The next bidirectional stream the peer opened; a unidirectional one is left for [acceptReceiveOnly]. */
    suspend fun acceptBidirectional(): IncomingStream.Bidirectional = bidirectional(edge.accepting { edge.incoming.bidirectional.take() })

    /** The next stream the peer opened to send only; a bidirectional one is left for [acceptBidirectional]. */
    suspend fun acceptReceiveOnly(): IncomingStream.ReceiveOnly = receiveOnly(edge.accepting { edge.incoming.unidirectional.take() })

    fun incomingOf(peer: PeerStream): IncomingStream =
        when (kindOf(QuicStreamId(peer.id))) {
            StreamKind.Bidirectional -> bidirectional(peer)
            StreamKind.Unidirectional -> receiveOnly(peer)
        }

    private fun bidirectional(peer: PeerStream) = IncomingStream.Bidirectional(both(QuicStreamId(peer.id)), peer.arrival)

    private fun receiveOnly(peer: PeerStream) =
        IncomingStream.ReceiveOnly(ReceiveHalf(connection, QuicStreamId(peer.id), readPolicy, maxFrameBytes), peer.arrival)

    private fun both(id: QuicStreamId) = BidiStream(openedSend(id), openedReceive(id))
}
