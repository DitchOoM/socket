package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding

internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection =
    if (js("global.window") == null) {
        NodeTcpConnection(config, binding)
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
