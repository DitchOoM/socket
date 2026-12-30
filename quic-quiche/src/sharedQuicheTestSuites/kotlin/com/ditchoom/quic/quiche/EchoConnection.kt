package com.ditchoom.quic.quiche

import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.readEach
import com.ditchoom.quic.write
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Serves one accepted connection the way the harness echo server does: echo every stream's bytes back on it, echo
 * every datagram, push one greeting stream, and hold the connection until the peer goes away.
 *
 * Streams and datagrams are echoed independently: a datagram-only client never opens a stream, and a stream client
 * never sends datagrams. Every stream is handled for the life of the connection, so a client's first stream frame that
 * arrives late (its first copy lost and the retransmission waiting out a PTO inflated by a lossy handshake) is still
 * echoed. Returns once the connection has ended.
 */
suspend fun echoConnection(connection: QuicConnection) {
    coroutineScope {
        val datagrams =
            launch {
                when (val negotiation = connection.datagrams) {
                    is DatagramNegotiation.Negotiated ->
                        negotiation.datagrams.let { datagrams -> datagrams.receiveEach { datagrams.send(it.unguarded()) } }
                    // A peer that carries no datagrams sends none to echo.
                    DatagramNegotiation.NotNegotiated -> Unit
                }
            }
        // A server-initiated stream toward the client with a fixed greeting, for clients that handle the peer's streams
        // (an HTTP/3 client's control and QPACK streams arrive this way). At a client's stream limit of zero it waits
        // until the connection ends.
        val push = launch { connection.openStream { sendGreeting(connection, send) } }
        connection.acceptEachStream {
            when (this) {
                is QuicStream -> echoStream(this)
                is QuicReceiveStream -> seam.readEach { }
            }
        }
        push.cancel()
        datagrams.cancel()
    }
}

/** Writes back every byte read from [stream]; the stream is finished once the peer finished. */
private suspend fun echoStream(stream: QuicStream) {
    val (send, receive) = stream
    receive.seam.readEach { bytes -> send.seam.write(bytes, policy = Deadline.UntilClosed) }
}

private suspend fun sendGreeting(
    connection: QuicConnection,
    send: QuicSendStream,
): StreamWrite {
    val greeting = connection.bufferFactory.allocate(GREETING.length.bytes)
    try {
        greeting.writeText(GREETING, Utf8.Strict)
        greeting.resetForRead()
        return send.seam.write(greeting, SendEnd.Finish)
    } finally {
        greeting.freeIfNeeded()
    }
}

private const val GREETING = "HELLO\n"
