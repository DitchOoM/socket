package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.tcp.nio.ByteBufferTcpConnection
import com.ditchoom.tcp.nio.SelectorTcpListener

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection = SeatTcpClientConnection(config)

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = SelectorTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        // Every JVM socket this library makes, the loop-seated ones (SeatTcpConnection) included.
        is ByteBufferTcpConnection<*> -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
