package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig

actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown = WriteShutdown.Unsupported
