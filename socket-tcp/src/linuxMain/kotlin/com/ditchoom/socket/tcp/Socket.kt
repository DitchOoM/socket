package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig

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
