package com.ditchoom.socket

/**
 * Linux implementation using io_uring for async I/O with OpenSSL TLS support.
 */
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = LinuxClientSocket(config)

/**
 * Linux server socket implementation using io_uring for async accept.
 */
actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = LinuxServerSocket(config)

internal actual fun ClientToServerSocket.completedTlsHandshake(): TlsHandshake =
    checkNotNull((this as LinuxClientSocket).handshake) { "No TLS handshake on $this" }

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is LinuxClientSocket -> shutdownWrite()
        is LinuxSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
