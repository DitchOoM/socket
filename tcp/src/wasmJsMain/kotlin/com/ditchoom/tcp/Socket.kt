package com.ditchoom.tcp

import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig

actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun TcpListener.Companion.allocate(config: TransportConfig): TcpListener =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown = WriteShutdown.Unsupported
