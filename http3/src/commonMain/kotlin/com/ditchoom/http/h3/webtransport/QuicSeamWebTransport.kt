package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamOpen
import com.ditchoom.quic.DatagramReceive
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SizedEncoder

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
 * send queue, never suspending: the core's answer, whole. [NeverThis.TooLarge] is the whole datagram's.
 */
internal fun <T> QuicLink.sendDatagram(
    value: T,
    prefixed: SessionPrefixed<T>,
): DatagramSend = connection.datagrams.send(value, prefixed)

/**
 * Hands [each] the connection's datagrams, oldest first, until none will arrive, and answers why. The buffer [each] is
 * given is the core's own receive-queue memory, valid only during that call: a zero-copy receiver parses it in place, a
 * queueing one copies it first. The connection has one receiver: a second call while one runs answers
 * [DatagramReceive.NotReceived.ReceiverBusy], so the HTTP/3 connection owns it once WebTransport is on.
 */
internal suspend fun QuicLink.receiveDatagrams(each: (ReadBuffer) -> Unit): DatagramReceive.NotReceived =
    connection.datagrams.receiveBuffers(each)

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

/**
 * Asks the core whether datagrams were negotiated, with a send it always refuses for size before it encodes or queues
 * anything: nothing is sent, and the refusal carries the largest datagram the connection takes now.
 */
internal fun QuicLink.peerDatagramRoom(): PeerDatagramRoom =
    when (val sent = connection.datagrams.send(Unit, NeverFits)) {
        is NeverThis.TooLarge -> PeerDatagramRoom.Negotiated(sent.maxBytes)
        Gone.NotNegotiated -> PeerDatagramRoom.NotNegotiated
        is Gone.ConnectionEnded -> PeerDatagramRoom.ConnectionEnded(sent.end)
        // Only a size check precedes the queue: a full queue means the channel is up.
        is NotNow.QueueFull -> PeerDatagramRoom.Negotiated(Int.MAX_VALUE.bytes)
        DatagramSend.Queued -> PeerDatagramRoom.Negotiated(Int.MAX_VALUE.bytes)
    }

// A value no datagram carries: its stated size is refused before it is encoded.
private object NeverFits : SizedEncoder<Unit> {
    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) = Unit

    override fun encodedBytes(
        value: Unit,
        context: EncodeContext,
    ): Int = NEVER_FITS_BYTES
}

// Under Int.MAX_VALUE: the core reads a stated size as size + 1, which the largest Int would wrap to "unstated".
private const val NEVER_FITS_BYTES: Int = Int.MAX_VALUE - 1
