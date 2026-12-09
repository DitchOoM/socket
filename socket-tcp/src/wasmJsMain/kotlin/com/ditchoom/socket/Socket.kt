package com.ditchoom.socket

actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown = WriteShutdown.Unsupported
