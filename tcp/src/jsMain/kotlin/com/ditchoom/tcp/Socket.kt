package com.ditchoom.tcp


internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection =
    if (js("global.window") == null) {
        NodeTcpConnection(config)
    } else {
        throw UnsupportedOperationException("Sockets are not supported in the browser")
    }

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener {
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
