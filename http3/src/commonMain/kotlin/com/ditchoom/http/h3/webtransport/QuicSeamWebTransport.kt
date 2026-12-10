package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.quic.DatagramReceive
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamOpen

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
internal suspend fun QuicLink.openRawStream(): StreamOpen<QuicStream> = connection.openStream()

/** Opens a stream this side only sends on, for a WebTransport session, as [openRawStream] does. */
internal suspend fun QuicLink.openRawSendStream(): StreamOpen<QuicSendStream> = connection.openSendStream()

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
    connection.datagrams.receiveEach(each)
