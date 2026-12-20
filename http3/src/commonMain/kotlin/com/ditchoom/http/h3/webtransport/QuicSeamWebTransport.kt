@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId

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
internal suspend fun QuicLink.openRawStream(wait: Deadline = Deadline.UntilClosed): StreamOpen<QuicStream> = connection.open(wait)

/** Opens a stream this side only sends on, for a WebTransport session, as [openRawStream] does. */
internal suspend fun QuicLink.openRawSendStream(wait: Deadline = Deadline.UntilClosed): StreamOpen<QuicSendStream> =
    connection.openUni(wait)

/**
 * Queues [value] as one datagram behind its session's Quarter Stream ID, [prefixed], encoded straight into the core's
 * send queue, never suspending: the core's answer, whole. A datagram past the connection's limit, the id included, is `Dropped.TooBig`.
 */
internal fun <T> QuicLink.sendDatagram(
    value: T,
    prefixed: SessionPrefixed<T>,
): DatagramSend = connection.encodedDatagrams.send(value, prefixed)

/**
 * Hands [each] the connection's datagrams, oldest first, until none will arrive, and answers why. The buffer [each] is
 * given is the core's own receive-queue memory, valid only during that call: a zero-copy receiver parses it in place, a
 * queueing one copies it first. The connection has one receiver: a second call while one runs throws
 * [com.ditchoom.io.datagram.ConcurrentReceiveException], so the HTTP/3 connection owns it once WebTransport is on.
 */
internal suspend fun QuicLink.receiveDatagrams(each: (ReadBuffer) -> Unit): DatagramReceipt.Closed =
    connection.datagrams.receiveEach { datagram -> each(datagram.unguarded()) }

/** What the connection's datagram channel says of the peer's `max_datagram_frame_size`. */
internal sealed interface PeerDatagramRoom {
    /** Both ends negotiated datagrams; one carries at most [maxBytes] now. */
    class Negotiated(
        val maxBytes: ByteCount,
    ) : PeerDatagramRoom

    /** This end or the peer offered none. */
    data object NotNegotiated : PeerDatagramRoom

    /** The connection ended, as [end] says. */
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : PeerDatagramRoom
}

/** Asks the connection whether datagrams were negotiated: its datagram endpoint's [Datagrams.maxPayload] is zero when they were not. */
internal fun QuicLink.peerDatagramRoom(): PeerDatagramRoom =
    when (val life = connection.life()) {
        is QuicConnectionLife.Ended -> PeerDatagramRoom.ConnectionEnded(life.end)
        is QuicConnectionLife.Open ->
            when (val max = connection.datagrams.maxPayload) {
                ByteCount.ZERO -> PeerDatagramRoom.NotNegotiated
                else -> PeerDatagramRoom.Negotiated(max)
            }
    }
