package com.ditchoom.socket

/** What [shutdownWrite] did. */
internal enum class WriteShutdown {
    /** Our direction ended: the peer reads to its end (TLS close_notify, then FIN), and reads here go on. */
    Sent,

    /** A socket this library did not make: nothing was sent, and our direction ends only when the socket closes. */
    Unsupported,
}

/**
 * Ends this side's direction after every byte written so far, and nothing else: reads go on until the peer ends its
 * own, and the peer may still write. Call it with no write in flight; a second call sends nothing more. Throws as a
 * write does when the connection is gone.
 *
 * The one seam each platform's sockets implement: JVM and Android `shutdownOutput` (after `SSLEngine` close_notify),
 * Node `end()`, Network.framework's final send, Linux `shutdown(SHUT_WR)` (after OpenSSL's close_notify).
 */
internal suspend fun ClientSocket.shutdownWrite(): WriteShutdown =
    when (this) {
        is HandshakenSocket -> socket.shutdownWrite()
        else -> platformShutdownWrite()
    }

/** [shutdownWrite] for this platform's own sockets; [WriteShutdown.Unsupported] for any other. */
internal expect suspend fun ClientSocket.platformShutdownWrite(): WriteShutdown
