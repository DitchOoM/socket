package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding

internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection = throw UnsupportedOperationException("Sockets are not supported in WASM")

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener =
    throw UnsupportedOperationException("Sockets are not supported in WASM")
