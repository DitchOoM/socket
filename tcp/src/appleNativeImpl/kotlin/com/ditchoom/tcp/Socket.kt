package com.ditchoom.tcp


/**
 * Allocates a client socket using Apple's Network.framework.
 *
 * Supports zero-copy data transfer with native NSData buffers.
 */
internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection = NWTcpConnection(config)

/**
 * Allocates a server socket using Apple's Network.framework.
 *
 * Returns zero-copy socket wrappers for accepted connections.
 */
internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = NWTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NWSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
