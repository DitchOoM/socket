package com.ditchoom.socket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

interface ServerSocket {
    suspend fun bind(
        port: Int = -1,
        host: String? = null,
        backlog: Int = 0,
    ): Flow<ClientSocket>

    fun isListening(): Boolean

    fun port(): Int

    suspend fun close()

    companion object
}

/**
 * Allocates the platform server socket, injecting [config] at allocation time. The config is applied
 * to every socket this server accepts (read/write policy, buffer factory, I/O tuning), so accepted
 * connections obey the same contract as client connections. Mirrors [ClientSocket.allocate].
 */
internal expect fun ServerSocket.Companion.allocate(config: TransportConfig = TransportConfig.Default): ServerSocket

/**
 * A TCP server bound to [port], from [ServerSocket.Companion.bind]. Every call suspends, never blocks a thread, and is
 * safe from a main thread.
 */
@ConnectionDsl
interface BoundServer {
    /** The port bound: the one asked for, or the one the system picked for port 0. */
    val port: Int

    /**
     * Runs [handler] for every accepted connection, each in its own coroutine, with the connection as the receiver; the
     * connection closes when its handler returns, throws or is cancelled. A handler that throws ends only its own
     * connection, never the server. Returns once the server is closed and every handler returned; cancel it to stop.
     */
    suspend fun serve(handler: @ConnectionDsl suspend ClientSocket.() -> Unit)

    /** Stops accepting; connections already accepted stay with their handlers. */
    suspend fun close()
}

internal class SocketServer(
    private val server: ServerSocket,
    private val accepted: Flow<ClientSocket>,
) : BoundServer {
    override val port: Int get() = server.port()

    override suspend fun serve(handler: suspend ClientSocket.() -> Unit) =
        coroutineScope {
            accepted.collect { socket ->
                launch {
                    try {
                        socket.handler()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // The handler's own throw ends its connection (End.Threw), never the server. Observers, when they
                        // land, are told it here.
                    } finally {
                        // A close finishes under a cancel on every platform (CloseUnderCancellationTests).
                        socket.close()
                    }
                }
            }
        }

    override suspend fun close() = server.close()

    override fun toString(): String = "BoundServer($server)"
}
