package com.ditchoom.socket

import com.ditchoom.buffer.flow.ReadResult
import kotlin.time.Duration

/**
 * A client socket that can connect to a remote server.
 *
 * A [ClientSocket] **is** a [com.ditchoom.buffer.flow.ByteStream] (via [SocketController]) — there is
 * no separate adapter. Buffer allocation and read/write policy are injected once via [TransportConfig]
 * at [ClientToServerSocket.open] time, not mutated on the socket.
 */
@OptIn(InternalSocketApi::class)
interface ClientSocket :
    SocketController,
    ByteIn,
    ByteOut {
    /** Bytes the caller owns and frees. */
    @Deprecated("The caller has to free what this answers. Use read { }, readEach { } or receive(decoder) { }, which lend the bytes.")
    override suspend fun read(deadline: Duration): ReadResult

    /** Bytes the caller owns and frees. */
    @Deprecated("The caller has to free what this answers. Use read { }, readEach { } or receive(decoder) { }, which lend the bytes.")
    override suspend fun read(): ReadResult =
        @Suppress("DEPRECATION")
        read(readPolicy.toDeadline())

    /** The TLS this connection carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. */
    val tls: Tls

    companion object
}

/**
 * Allocates the platform client socket, injecting [config] **at allocation time** so the concrete
 * implementation can be chosen from it (e.g. JVM I/O strategy; datagram-vs-stream for UDP) and so the
 * connection's [com.ditchoom.buffer.flow.ReadPolicy] / [com.ditchoom.buffer.flow.WritePolicy] are real
 * immutable vals rather than reassigned at [ClientToServerSocket.open]. Config is injected once, here;
 * [ClientToServerSocket.open] does not take it.
 */
expect fun ClientSocket.Companion.allocate(config: TransportConfig = TransportConfig.Default): ClientToServerSocket
