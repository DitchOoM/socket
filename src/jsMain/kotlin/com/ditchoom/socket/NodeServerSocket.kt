package com.ditchoom.socket

import com.ditchoom.buffer.JsBuffer
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.Int8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class NodeServerSocket(
    private val config: TransportConfig = TransportConfig(),
) : ServerSocket {
    private var server: Server? = null

    /** Every accepted connection still open, so closing the server ends each one, its reads included. */
    private val acceptedConnections = mutableListOf<NodeSocket>()

    override suspend fun bind(
        port: Int,
        host: String?,
        backlog: Int,
    ): Flow<ClientSocket> {
        val server = Net.createServer()
        val connections = acceptedConnections
        val flow =
            callbackFlow {
                server.on<Socket>("connection") { clientSocket ->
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
                    clientSocket.on("close") { _ ->
                        connections.remove(nodeSocket)
                        clientSocket.removeAllListeners()
                        // No error came first, so the peer closed gracefully.
                        nodeSocket.endIncoming(SocketClosedException.EndOfStream())
                        nodeSocket.isClosed = true
                    }
                    clientSocket.on("error") { e ->
                        connections.remove(nodeSocket)
                        clientSocket.removeAllListeners()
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
