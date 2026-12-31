@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class, EngineApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.EncodedDatagramNegotiation
import com.ditchoom.quic.EncodedDatagrams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.EngineApi

// The WebTransport half of the one place HTTP/3 touches QUIC (QuicSeam.kt is the other): a stream handed past HTTP/3's
// framing, and the connection's datagrams.

/**
 * A stream past HTTP/3's framing: the core's own directions, which the WebTransport layer reads with
 * `readKeeping` / `receive` and writes with no HTTP/3 type in between. The type and session id that routed it were read
 * off the stream by HTTP/3's reader and given back unread-after, so the stream still holds every byte after them: there
 * is no copied head to serve first.
 */
internal sealed interface RawStream {
    /** The stream's id, which says who opened it and in which directions it flows. */
    val id: QuicStreamId

    /** A bidirectional stream. */
    class Both(
        val send: QuicSendStream,
        val receive: QuicReceiveStream,
    ) : RawStream {
        override val id: QuicStreamId get() = receive.id
    }

    /** A stream the peer opened to send on, or a bidirectional one this side reads alone. */
    class ReceiveOnly(
        val receive: QuicReceiveStream,
    ) : RawStream {
        override val id: QuicStreamId get() = receive.id
    }

    /** A stream this side opened to send on. */
    class SendOnly(
        val send: QuicSendStream,
    ) : RawStream {
        override val id: QuicStreamId get() = send.id
    }
}

/** What [H3Stream.handOver] answered. */
internal sealed interface StreamHandOver {
    /** The stream is now the caller's, as [stream]. */
    class Handed(
        val stream: RawStream,
    ) : StreamHandOver

    /** An earlier hand-over took the stream; nothing changed. */
    data object AlreadyHandedOver : StreamHandOver
}

/** Opens a bidirectional stream for a WebTransport session: the core's own, with no HTTP/3 type around it. */
internal suspend fun QuicLink.openRawStream(wait: Deadline = Deadline.UntilClosed): Outcome<QuicStream, StreamNotOpened> =
    connection.open(wait)

/** Opens a stream this side only sends on, for a WebTransport session, as [openRawStream] does. */
internal suspend fun QuicLink.openRawSendStream(wait: Deadline = Deadline.UntilClosed): Outcome<QuicSendStream, StreamNotOpened> =
    connection.openUni(wait)

/**
 * What a connection's datagrams are to the WebTransport layer, as the QUIC connection settled them in its handshake
 * ([QuicConnection.datagrams], RFC 9221 section 3): the endpoint and the encoding send queue of a connection whose peer agreed to carry
 * datagrams, or none. A session's datagrams are made from a [Negotiated] only, so a session on a connection without them has no
 * send to answer `TooBig` for.
 */
internal sealed interface LinkDatagrams {
    /** The peer agreed: [endpoint] is the connection's datagram endpoint, and [encoded] its send queue that takes a value encoded in place. */
    class Negotiated(
        val endpoint: Datagrams.OnePeer,
        val encoded: EncodedDatagrams,
    ) : LinkDatagrams

    /** The peer, or this end, did not agree to carry datagrams. */
    data object NotNegotiated : LinkDatagrams
}

/** [QuicConnection.datagrams] of this link's connection, as the WebTransport layer holds it. */
internal fun QuicLink.linkDatagrams(): LinkDatagrams {
    val endpoint = connection.datagrams
    val encoded = connection.encodedDatagrams
    return when (endpoint) {
        is DatagramNegotiation.Negotiated ->
            when (encoded) {
                is EncodedDatagramNegotiation.Negotiated -> LinkDatagrams.Negotiated(endpoint.datagrams, encoded.encoded)
                EncodedDatagramNegotiation.NotNegotiated -> LinkDatagrams.NotNegotiated
            }
        DatagramNegotiation.NotNegotiated -> LinkDatagrams.NotNegotiated
    }
}

/**
 * Queues [value] as one datagram behind its session's Quarter Stream ID, [prefixed], encoded straight into the core's
 * send queue, never suspending: the core's answer, whole. A datagram past the connection's limit, the id included, is `Dropped.TooBig`.
 */
internal fun <T> LinkDatagrams.Negotiated.sendDatagram(
    value: T,
    prefixed: SessionPrefixed<T>,
): DatagramSend = encoded.send(value, prefixed)

/**
 * Hands [each] the connection's datagrams, oldest first, until none will arrive, and answers why. The buffer [each] is
 * given is the core's own receive-queue memory, valid only during that call: a zero-copy receiver parses it in place, a
 * queueing one copies it first. The connection has one receiver: a second call while one runs throws
 * [com.ditchoom.io.datagram.ConcurrentReceiveException], so the HTTP/3 connection owns it once WebTransport is on. A connection
 * whose datagrams are not negotiated receives none: it answers closed at once.
 */
internal suspend fun QuicLink.receiveDatagrams(each: (ReadBuffer) -> Unit): DatagramReceipt.Closed =
    when (val datagrams = connection.datagrams) {
        is DatagramNegotiation.Negotiated -> datagrams.datagrams.receiveEach { datagram -> each(datagram.unguarded()) }
        DatagramNegotiation.NotNegotiated -> DatagramReceipt.Closed()
    }

/** What the connection says of the peer's `max_datagram_frame_size`: carried, or why not. */
internal sealed interface PeerDatagramRoom {
    /** Both ends negotiated datagrams: [datagrams] is what a session's datagrams are made from. */
    class Negotiated(
        val datagrams: LinkDatagrams.Negotiated,
    ) : PeerDatagramRoom

    /** This end or the peer offered none. */
    data object NotNegotiated : PeerDatagramRoom

    /** The connection ended, as [end] says. */
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : PeerDatagramRoom
}

/** Asks the connection whether datagrams were negotiated: its handshake settled it ([QuicConnection.datagrams]). */
internal fun QuicLink.peerDatagramRoom(): PeerDatagramRoom =
    when (val life = connection.life()) {
        is QuicConnectionLife.Ended -> PeerDatagramRoom.ConnectionEnded(life.end)
        is QuicConnectionLife.Open ->
            when (val carried = linkDatagrams()) {
                is LinkDatagrams.Negotiated -> PeerDatagramRoom.Negotiated(carried)
                LinkDatagrams.NotNegotiated -> PeerDatagramRoom.NotNegotiated
            }
    }
