package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.PinnedRadioUnavailable
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.SocketNotOpened
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.transport.PeerCertificateRejection
import kotlin.time.Duration

/** Every failure a caller of the edge can receive. */
internal sealed interface OpFailure {
    class DeadlinePassed(
        val bound: Duration,
    ) : OpFailure
}

/** A failure that is an exception, raised on the caller's thread or resumed into its continuation. */
internal sealed interface Raised : OpFailure {
    /** What an open of a socket that failed is told as: a named end or refusal, never what a step happened to throw ([Thrown]). */
    sealed interface NotOpened : Raised

    class ConnEnded(
        val end: ConnEnd,
    ) : NotOpened

    /** A write, an open or a datagram came after the close point of a close that ends with [end]; a typed frame cut short resets its stream. */
    class PastClose(
        val end: ConnEnd,
    ) : Raised

    class ReadRefused(
        val stream: QuicStreamId,
        val code: Int,
    ) : Raised

    /** What one operation's own attempt threw; the stream table is left consistent. */
    class Thrown(
        val exception: Exception,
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

    /** A link was asked of a stream whose [side] its callers had used: a stream is one link's or its callers'. */
    class LinkAfterUse(
        val stream: QuicStreamId,
        val side: QuicStreamSide,
    ) : Raised

    /** A linked stream was used by a coroutine that does not run inside the stream's connection. */
    data object OutsideConnection : Raised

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

    /** The socket, or what its loop needs for it, could not be opened. */
    class SocketRefused(
        val refusal: SocketNotOpened,
    ) : NotOpened

    /** The radio a pinned client asked for had no network to open its socket on, for [reason]. */
    class RadioUnavailable(
        val radio: NetworkKind.Radio,
        val reason: PinnedRadioUnavailable,
    ) : NotOpened

    /** The system refused the client's socket the network access it needs, before its connection was built. */
    class AccessDenied(
        val denial: QuicAccessDenial,
    ) : Raised

    /** The server's chain was not kept whole for its check, which therefore fails as [rejection]. */
    class ChainRefused(
        val rejection: PeerCertificateRejection,
    ) : Raised
}
