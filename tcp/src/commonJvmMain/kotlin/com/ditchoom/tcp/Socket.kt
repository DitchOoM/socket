package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.tcp.nio.ByteBufferTcpConnection
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection = SeatTcpClientConnection(config)

internal actual fun TcpListener.Companion.allocate(config: TransportConfig): TcpListener = SelectorTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        // Every JVM socket this library makes, the loop-seated ones (SeatTcpConnection) included.
        is ByteBufferTcpConnection<*> -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
