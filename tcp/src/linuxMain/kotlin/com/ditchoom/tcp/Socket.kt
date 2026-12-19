package com.ditchoom.tcp


/**
 * Linux implementation using io_uring for async I/O with OpenSSL TLS support.
 */
internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection = LinuxTcpConnection(config)

/**
 * Linux server socket implementation using io_uring for async accept.
 */
internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = LinuxTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is LinuxTcpConnection -> shutdownWrite()
        is LinuxSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
