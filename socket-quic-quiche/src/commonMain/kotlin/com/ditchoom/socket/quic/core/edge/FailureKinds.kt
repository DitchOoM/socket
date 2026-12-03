package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.NetworkRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.QuicAccessDenial
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.quic.core.udp.SpecLayoutMismatch
import com.ditchoom.socket.transport.NetworkKind
import kotlin.time.Duration

/** Every failure a caller of the edge can receive. */
internal sealed interface OpFailure {
    class DeadlinePassed(
        val bound: Duration,
    ) : OpFailure
}

/** A failure that is an exception, raised on the caller's thread or resumed into its continuation. */
internal sealed interface Raised : OpFailure {
    class ConnEnded(
        val end: ConnEnd,
    ) : Raised

    /** A write, an open or a datagram came after the close point of a close that ends with [end]; a typed frame cut short resets its stream. */
    class PastClose(
        val end: ConnEnd,
    ) : Raised

    /** quiche refused a write with [code]; a stopped or reset stream carries the peer's [peer] code. */
    class WriteRefused(
        val stream: QuicStreamId,
        val code: Int,
        val peer: QuicAppErrorCode,
    ) : Raised

    class ReadRefused(
        val stream: QuicStreamId,
        val code: Int,
    ) : Raised

    /** What one operation's own attempt threw; the stream table is left consistent. */
    class Thrown(
        val exception: Exception,
    ) : Raised

    /** A typed stream refused a frame, or a call on it. */
    class Typed(
        val stream: QuicStreamId,
        val failure: TypedFailure,
    ) : Raised

    /** The caller already closed this side of the stream. */
    class StreamClosed(
        val stream: QuicStreamId,
        val side: QuicStreamSide,
    ) : Raised

    /** A read came while another read of the stream was still out: a stream has one reader at a time. */
    class ReadInProgress(
        val stream: QuicStreamId,
    ) : Raised

    /** A call on a direction a unidirectional stream does not have: a read of a send-only one, a write of a receive-only one. */
    class NoSuchDirection(
        val stream: QuicStreamId,
        val side: QuicStreamSide,
    ) : Raised

    /** A write was handed memory quiche cannot read in place. */
    class NotNative(
        val stream: QuicStreamId,
        val buffer: ReadBuffer,
    ) : Raised

    /** The connect's factory makes memory the connection cannot carry datagrams in. */
    class FactoryNotNative(
        val buffer: ReadBuffer,
    ) : Raised

    /** The route to the peer named no local address to bind. */
    class RouteUnresolved(
        val reason: RouteProbeFailure,
    ) : Raised

    /** The connect's loop, or set of loops, stopped for [end] before its handshake completed. */
    class LoopsClosed(
        val end: LoopEnd,
    ) : Raised

    /** A second call asked to handle a connection's streams while a first still does. */
    data object StreamsHandled : Raised

    /** The native stack could not open the socket or the loop's poller. */
    class SocketRefused(
        val refusal: NativeSocketRefusal,
    ) : Raised

    /** The loaded `qnet` lays its socket spec block out differently from this code. */
    class SpecLayoutRefused(
        val mismatch: SpecLayoutMismatch,
    ) : Raised

    /** Network.framework failed the client's connection before it was ready. */
    class NetworkRefused(
        val refusal: NetworkRefusal,
    ) : Raised

    /** The radio a pinned client asked for had no network to open its socket on, for [reason]. */
    class RadioUnavailable(
        val radio: NetworkKind.Radio,
        val reason: PinnedRadioUnavailable,
    ) : Raised

    /** The system refused the client's socket the network access it needs, before its connection was built. */
    class AccessDenied(
        val denial: QuicAccessDenial,
    ) : Raised

    /** The server's chain was not kept whole for its check, which therefore fails as [rejection]. */
    class ChainRefused(
        val rejection: ServerCertificateRejection,
    ) : Raised
}
