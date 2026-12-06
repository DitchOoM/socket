package com.ditchoom.socket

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
actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = NWServerWrapper(config)

internal actual fun ClientToServerSocket.completedTlsHandshake(): TlsHandshake =
    checkNotNull((this as NWClientSocketWrapper).handshake) { "No TLS handshake on $this" }

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is NWSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
