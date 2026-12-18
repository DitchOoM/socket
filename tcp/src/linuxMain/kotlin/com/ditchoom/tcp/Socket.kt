package com.ditchoom.tcp

import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TransportConfig

/**
 * Linux implementation using io_uring for async I/O with OpenSSL TLS support.
 */
internal actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection = LinuxTcpConnection(config)

/**
 * Linux server socket implementation using io_uring for async accept.
 */
internal actual fun PlatformTcpListener.Companion.allocate(config: TransportConfig): PlatformTcpListener = LinuxTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is LinuxTcpConnection -> shutdownWrite()
        is LinuxSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
