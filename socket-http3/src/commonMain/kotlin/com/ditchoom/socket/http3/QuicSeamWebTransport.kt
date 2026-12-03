package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.DatagramReceive
import com.ditchoom.socket.quic.DatagramSend
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamOpen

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
 * Queues one datagram of [prefix] then [payload] (a session's quarter stream id, then the application's bytes) in the
 * core's one copy into its send queue, never suspending: the core's answer, whole. [DatagramSend.NotSent.TooLarge]
 * reports the room left for [payload] after the prefix, which is how a session learns the largest payload it can send.
 */
internal fun QuicLink.sendDatagram(
    prefix: ReadBuffer,
    payload: ReadBuffer,
): DatagramSend = connection.datagrams.send(prefix, payload)

/**
 * Hands [each] the connection's datagrams, oldest first, until none will arrive, and answers why. The buffer [each] is
 * given is the core's own receive-queue memory, valid only during that call: a zero-copy receiver parses it in place, a
 * queueing one copies it first. The connection has one receiver: a second call while one runs answers
 * [DatagramReceive.NotReceived.ReceiverBusy], so the HTTP/3 connection owns it once WebTransport is on.
 */
internal suspend fun QuicLink.receiveDatagrams(each: (ReadBuffer) -> Unit): DatagramReceive.NotReceived =
    connection.datagrams.receiveEach(each)
