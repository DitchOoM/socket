package com.ditchoom.socket

import com.ditchoom.socket.internal.seat.SeatClientToServerSocket
import com.ditchoom.socket.nio.ByteBufferClientSocket
import com.ditchoom.socket.nio.SelectorServerSocket

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = SeatClientToServerSocket(config)

actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = SelectorServerSocket(config)

internal actual fun ClientToServerSocket.completedTlsHandshake(): TlsHandshake =
    checkNotNull((this as ByteBufferClientSocket<*>).tlsHandler) { "No TLS handshake on $this" }.settled

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        // Every JVM socket this library makes, the loop-seated ones (SeatClientSocket) included.
        is ByteBufferClientSocket<*> -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
