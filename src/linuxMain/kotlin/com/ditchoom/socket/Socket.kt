package com.ditchoom.socket

import com.ditchoom.socket.epoll.EpollClientSocket
import com.ditchoom.socket.epoll.EpollServerSocket
import com.ditchoom.socket.epoll.EpollSocket

/** Linux: io_uring, or an owned epoll loop ([LinuxTcpTransport]), with OpenSSL TLS. */
actual fun ClientSocket.Companion.allocate(config: TransportConfig): ClientToServerSocket =
    when (linuxTcpTransport) {
        LinuxTcpTransport.IoUring -> LinuxClientSocket(config)
        LinuxTcpTransport.Epoll -> EpollClientSocket(config)
    }

actual fun ServerSocket.Companion.allocate(config: TransportConfig): ServerSocket =
    when (linuxTcpTransport) {
        LinuxTcpTransport.IoUring -> LinuxServerSocket(config)
        LinuxTcpTransport.Epoll -> EpollServerSocket(config)
    }

internal actual fun ClientToServerSocket.completedTlsHandshake(): TlsHandshake =
    checkNotNull(if (this is EpollClientSocket) handshake else (this as LinuxClientSocket).handshake) { "No TLS handshake on $this" }

internal actual suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown =
    when (this) {
        is LinuxClientSocket -> shutdownWrite()
        is LinuxSocketWrapper -> shutdownWrite()
        is EpollSocket -> shutdownWrite()
        else -> WriteShutdown.Unsupported
    }
