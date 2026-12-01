package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAccept
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.core.conn.HandshakeFate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A [CoreServer] as the public [QuicListener]: each accepted connection in its public shape. */
internal class CoreListener(
    private val server: CoreServer,
) : QuicListener {
    override val port: Int get() = server.port

    override suspend fun accept(): QuicAccept =
        when (val next = next()) {
            is Offered.Ready -> QuicAccept.Accepted(next.connection)
            is Offered.NeverEstablished, is Offered.Closed -> QuicAccept.Closed
        }

    /** The next connection the server offered and that has not ended unestablished, or [Offered.Closed] once it stopped. */
    private suspend fun next(): Offered {
        while (true) {
            val next = server.next()
            if (next.isClosed) return Offered.Closed
            when (val offered = next.getOrThrow().offered()) {
                is Offered.Ready, is Offered.Closed -> return offered
                is Offered.NeverEstablished -> Unit
            }
        }
    }

    override suspend fun handleConnections(handler: suspend (QuicConnection) -> Unit) =
        coroutineScope {
            while (true) {
                when (val accepted = next()) {
                    is Offered.Closed, is Offered.NeverEstablished -> break
                    is Offered.Ready -> launch(Dispatchers.Default) { accepted.connection.asBlock(handler) }
                }
            }
        }

    override suspend fun close() = server.close()
}

/** What an offered server connection came to once its handshake was decided. */
private sealed interface Offered {
    class Ready(
        val connection: CoreQuicConnection,
    ) : Offered

    /** Offered at its client's 0-RTT, it ended before its handshake completed and before it was taken. */
    data object NeverEstablished : Offered

    /** The server stopped: nothing more is offered. */
    data object Closed : Offered
}

/**
 * This connection in its public shape as the server offered it: established, or with its client's 0-RTT accepted, so a
 * handler answers a replay-safe early request before the handshake completes. One that ended before completing its
 * handshake by the time it is taken is skipped.
 */
private suspend fun CoreConnection.offered(): Offered =
    when (val end = end()) {
        is EdgeEnd.Open -> Offered.Ready(settledPublic())
        is EdgeEnd.Ended ->
            when (end.handshake) {
                is HandshakeFate.Completed -> Offered.Ready(settledPublic())
                is HandshakeFate.NotCompleted -> Offered.NeverEstablished
            }
    }
