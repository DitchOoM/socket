@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.ChunkedReads
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ConnectionDsl
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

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
    private val watch: Watch = Watch.Off,
) : BoundServer {
    override val port: Int get() = server.port()

    override suspend fun serve(handler: suspend ClientSocket.() -> Unit) =
        coroutineScope {
            accepted.collect { socket ->
                launch {
                    try {
                        observeAccepted(socket)
                        socket.handler()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // The handler's own throw ends its connection, never the server: its observer sees End.Threw.
                        socket.scopedReads.let { if (it is ChunkedReads) it.threw(e) }
                    } finally {
                        // A close finishes under a cancel on every platform (CloseUnderCancellationTests).
                        socket.close()
                    }
                }
            }
        }

    override suspend fun close() = server.close()

    /** Tells the observer, when one watches, that [socket] was accepted, and arms its end. */
    private suspend fun observeAccepted(socket: ClientSocket) {
        if (watch !is Watch.On) return
        val at = LinkNames.next("tcp")
        val remotePort = socket.remotePort()
        watch.tell { Accepted(remotePort, at) }
        socket.scopedReads.let { if (it is ChunkedReads) it.observe(watch, at) }
    }

    override fun toString(): String = "BoundServer($server)"
}
