package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.internal.seat.SeatClientToServerSocket
import com.ditchoom.socket.nio.ByteBufferClientSocket
import com.ditchoom.socket.nio.SelectorServerSocket

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = SeatClientToServerSocket(config)

internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = SelectorServerSocket(config)

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        // Every JVM socket this library makes, the loop-seated ones (SeatClientSocket) included.
        is ByteBufferClientSocket<*> -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
