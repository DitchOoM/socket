package com.ditchoom.tcp

import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig

/**
 * Allocates a client socket using Apple's Network.framework.
 *
 * Supports zero-copy data transfer with native NSData buffers.
 */
internal actual fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection = NWTcpConnection(config)

/**
 * Allocates a server socket using Apple's Network.framework.
 *
 * Returns zero-copy socket wrappers for accepted connections.
 */
internal actual fun PlatformTcpListener.Companion.allocate(config: TransportConfig): PlatformTcpListener = NWTcpListener(config)

internal actual suspend fun TcpConnection.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NWSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
