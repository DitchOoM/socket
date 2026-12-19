package com.ditchoom.tcp


internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener =
    throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown = WriteShutdown.Unsupported
