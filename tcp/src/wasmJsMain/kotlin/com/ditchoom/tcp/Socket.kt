package com.ditchoom.tcp

import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig

internal actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun PlatformTcpListener.Companion.allocate(config: TransportConfig): PlatformTcpListener =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown = WriteShutdown.Unsupported
