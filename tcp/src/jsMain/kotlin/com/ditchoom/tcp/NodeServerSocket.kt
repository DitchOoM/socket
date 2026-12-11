package com.ditchoom.tcp

import com.ditchoom.buffer.JsBuffer
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.Int8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class NodeServerSocket(
    private val config: TransportConfig = TransportConfig.Default,
) : ServerSocket {
    private var server: Server? = null

    /** Every accepted connection still open, so closing the server ends each one, its reads included. */
    private val acceptedConnections = mutableListOf<NodeSocket>()

    /**
     * Connections Node accepted that no collector of [bind]'s flow took. Half-open, they stay up after the client's end
     * (nothing here ends them), so [close] destroys them: Node's `close` waits for every connection.
     */
    private val untaken = mutableSetOf<Socket>()

    override suspend fun bind(
        port: Int,
        host: String?,
        backlog: Int,
    ): Flow<ClientSocket> {
        val server = halfOpenServer()
        val connections = acceptedConnections
        val untaken = untaken
        // First of the listeners: a collector's, if one runs, takes the connection back out.
        server.on<Socket>("connection") { clientSocket -> untaken.add(clientSocket) }
        val flow =
            callbackFlow {
                server.on<Socket>("connection") { clientSocket ->
                    untaken.remove(clientSocket)
                    val nodeSocket = NodeSocket(config)
                    connections.add(nodeSocket)
                    nodeSocket.isClosed = false
                    nodeSocket.netSocket = clientSocket
                    clientSocket.on("data") { data ->
                        val result = int8ArrayOf(data)
                        val buffer = JsBuffer(result)
                        buffer.position(result.length)
                        buffer.resetForRead()
                        nodeSocket.received(clientSocket, buffer, result.length)
                    }
                    // The client's end: reads drain what came before it, then end; this side may still write.
                    clientSocket.on("end") { _ -> nodeSocket.endIncoming(SocketClosedException.EndOfStream()) }
                    clientSocket.on("close") { _ ->
                        connections.remove(nodeSocket)
                        clientSocket.removeAllListeners()
                        clientSocket.on("error") { _ -> }
                        // No error came first, so the peer closed gracefully.
                        nodeSocket.endIncoming(SocketClosedException.EndOfStream())
                        nodeSocket.isClosed = true
                    }
                    clientSocket.on("error") { e ->
                        connections.remove(nodeSocket)
                        clientSocket.removeAllListeners()
                        clientSocket.on("error") { _ -> }
                        nodeSocket.hadTransmissionError = true
                        nodeSocket.endIncoming(wrapNodeError(e, null))
                        nodeSocket.isClosed = true
                    }
                    trySend(nodeSocket).getOrThrow()
                }
                server.on("close") {
                    channel.close()
                }
                awaitClose {
                    destroyAllConnections()
                    // Only what this flow added: a `close` racing this end waits on the server's `close` event.
                    server.removeAllListeners("connection")
                    server.unref()
                    server.close { }
                }
            }

        server.listenSuspend(port, host, backlog)
        this@NodeServerSocket.server = server
        return flow
    }

    /**
     * Destroys every accepted connection and ends its reads: its listeners go with it, so a read waiting on one would
     * otherwise wait forever (no `close` event comes to end it).
     */
    private fun destroyAllConnections() {
        acceptedConnections.forEach { connection -> connection.netSocket?.let(connection::cleanSocket) }
        acceptedConnections.clear()
        untaken.forEach { it.destroy() }
        untaken.clear()
    }

    @Suppress("MemberVisibilityCanBePrivate")
    fun int8ArrayOf(
        @Suppress("UNUSED_PARAMETER") obj: Any,
    ): Int8Array =
        js(
            """
            if (Buffer.isBuffer(obj)) {
                // Zero-copy view into the Node.js Buffer
                return new Int8Array(obj.buffer, obj.byteOffset, obj.byteLength)
            } else {
                var buf = Buffer.from(obj);
                return new Int8Array(buf.buffer, buf.byteOffset, buf.byteLength)
            }
        """,
        ) as Int8Array

    override fun isListening() = server?.listening ?: false

    override fun port() = server?.address()?.port ?: -1

    override suspend fun close() {
        val server = server ?: return
        if (!isListening()) return
        destroyAllConnections()
        suspendCoroutine {
            // Don't removeAllListeners before close — the callbackFlow's "close"
            // handler needs to fire to close the channel and complete the flow.
            server.close { it.resume(Unit) }
        }
        server.removeAllListeners()
        server.unref()
    }
}

suspend fun Server.listenSuspend(
    port: Int,
    host: String?,
    backlog: Int,
) {
    suspendCancellableCoroutine { cont ->
        // Handle errors (e.g., port already in use)
        on<Any>("error") { error ->
            if (!cont.isCompleted) {
                val message = error.asDynamic().message as? String ?: "Server error"
                cont.resumeWithException(SocketIOException(message))
            }
        }

        if (host != null && port != -1) {
            listen(port, host, backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else if (port != -1) {
            listen(port, backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else if (host != null) {
            listen(host = host, backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        } else {
            listen(backlog = backlog) {
                if (!cont.isCompleted) {
                    cont.resume(Unit)
                }
            }
        }
        cont.invokeOnCancellation {
            removeAllListeners()
            unref()
            close { }
        }
    }
}

/** A `net` server whose connections stay half-open: a client's end ends reads only, and ours is sent separately. */
private fun halfOpenServer(): Server = js("require('net').createServer({ allowHalfOpen: true })").unsafeCast<Server>()
