package com.ditchoom.tcp

import com.ditchoom.transport.ByteIn
import com.ditchoom.transport.ByteOut
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketController
import com.ditchoom.transport.TransportConfig

/**
 * A client socket that can connect to a remote server.
 *
 * A [ClientSocket] reads through [read], [readEach], [receive] and [receiveEach], which lend the bytes, and
 * writes through [com.ditchoom.buffer.flow.ByteSink]. Buffer allocation and read/write policy are injected once via [TransportConfig]
 * at [ClientToServerSocket.open] time, not mutated on the socket.
 */
@OptIn(InternalSocketApi::class)
interface ClientSocket :
    SocketController,
    ByteIn,
    ByteOut {
    /** The TLS this connection carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. */
    val tls: Tls

    companion object
}
