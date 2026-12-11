package com.ditchoom.tcp

import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig

/**
 * Linux implementation using io_uring for async I/O with OpenSSL TLS support.
 */
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket = LinuxClientSocket(config)

/**
 * Linux server socket implementation using io_uring for async accept.
 */
internal actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket = LinuxServerSocket(config)

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is LinuxClientSocket -> shutdownWrite()
        is LinuxSocketWrapper -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
