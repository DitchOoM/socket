package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig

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
