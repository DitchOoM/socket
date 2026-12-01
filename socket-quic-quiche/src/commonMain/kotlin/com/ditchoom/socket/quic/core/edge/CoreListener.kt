package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicAccept
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.core.conn.HandshakeFate
import com.ditchoom.socket.quic.core.life.Tier
import com.ditchoom.socket.quic.core.life.Tiers
import com.ditchoom.socket.quic.reportOnThisThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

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

    /**
     * The next connection the server offered (its handshake completed, or its client's 0-RTT was accepted), or
     * [Offered.Closed] once the server stopped.
     */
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

    /**
     * Each handler runs on its own: one that throws has its connection closed at once by its block, and the listener
     * and the other connections go on.
     */
    override suspend fun handleConnections(handler: suspend (QuicConnection) -> Unit) =
        supervisorScope {
            while (true) {
                when (val accepted = next()) {
                    is Offered.Closed, is Offered.NeverEstablished -> break
                    is Offered.Ready -> launch(Dispatchers.Default) { handled(accepted.connection, handler) }
                }
            }
        }

    /**
     * Runs [handler] as [connection]'s block. An exception it throws has closed that connection at once and goes no
     * further; an `Error` reaches the thread's uncaught handler, as the process tier says.
     */
    private suspend fun handled(
        connection: CoreQuicConnection,
        handler: suspend (QuicConnection) -> Unit,
    ) {
        handlerCode(failed = ::connectionHandlerFailed) { connection.asBlock(handler) }
    }

    override suspend fun close() = server.close()
}

/** A connection handler's failure is its connection's alone, an `Error` excepted. */
private fun connectionHandlerFailed(failure: Throwable) {
    when (Tiers.of(failure)) {
        Tier.Connection -> Unit
        Tier.Process -> reportOnThisThread(failure)
    }
}

/** What an offered server connection came to once its handshake was decided. */
private sealed interface Offered {
    class Ready(
        val connection: CoreQuicConnection,
    ) : Offered

    /** Offered at its client's 0-RTT, it ended before its handshake completed. */
    data object NeverEstablished : Offered

    /** The server stopped: nothing more is offered. */
    data object Closed : Offered
}

/**
 * This connection in its public shape, as the server offered it: once its handshake completed or its client's 0-RTT
 * was accepted. One that ended since without completing its handshake is never handed out.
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
