package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportException

internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection {
    requireSockets()
    return NodeTcpConnection(config, binding)
}

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener {
    requireSockets()
    return NodeTcpListener(config)
}

/** One target serves Node and browsers, and a browser has no sockets. A bundler may give a page a `process`, but none with Node's version. */
private fun requireSockets() {
    val onNode = js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean
    if (!onNode) throw TransportException(IoFault.NoSockets)
}
