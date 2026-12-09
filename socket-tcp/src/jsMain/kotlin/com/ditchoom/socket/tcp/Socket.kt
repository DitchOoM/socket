package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig

actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket =
    if (js("global.window") == null) {
        NodeClientSocket(config)
    } else {
        throw UnsupportedOperationException("Sockets are not supported in the browser")
    }

internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket {
    if (js("global.window") == null) {
//        throw UnsupportedOperationException("Not implemented yet")
        return NodeServerSocket(config)
    } else {
        throw UnsupportedOperationException("Sockets are not supported in the browser")
    }
}

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NodeSocket -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
