package com.ditchoom.tcp

import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig

/**
 * Allocates a client socket using Apple's Network.framework.
 *
 * Supports zero-copy data transfer with native NSData buffers.
 */
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = NWClientSocketWrapper(config)

/**
 * Allocates a server socket using Apple's Network.framework.
 *
 * Returns zero-copy socket wrappers for accepted connections.
 */
internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = NWServerWrapper(config)

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NWSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
