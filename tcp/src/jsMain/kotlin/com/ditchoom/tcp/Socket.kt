package com.ditchoom.tcp

import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig

actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection =
    if (js("global.window") == null) {
        NodeTcpConnection(config)
    } else {
        throw UnsupportedOperationException("Sockets are not supported in the browser")
    }

internal actual fun TcpListener.Companion.allocate(config: TransportConfig): TcpListener {
    if (js("global.window") == null) {
//        throw UnsupportedOperationException("Not implemented yet")
        return NodeTcpListener(config)
    } else {
        throw UnsupportedOperationException("Sockets are not supported in the browser")
    }
}

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NodeSocket -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
