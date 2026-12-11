package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatClientToServerSocket
import com.ditchoom.tcp.nio.ByteBufferClientSocket
import com.ditchoom.tcp.nio.SelectorServerSocket
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = SeatClientToServerSocket(config)

internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = SelectorServerSocket(config)

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        // Every JVM socket this library makes, the loop-seated ones (SeatClientSocket) included.
        is ByteBufferClientSocket<*> -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
