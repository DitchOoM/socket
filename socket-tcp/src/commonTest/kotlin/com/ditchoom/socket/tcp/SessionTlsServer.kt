package com.ditchoom.socket.tcp

import com.ditchoom.socket.TlsVersion

/** How a server says a connection's handshake went. */
internal enum class HandshakeSeen { Full, Resumed }

/**
 * A loopback TLS server presenting [AlpnTestCertificate] that answers the first bytes a connection sends with the
 * [HandshakeSeen] its own TLS library reports for it. It listens on two ports and would resume either's sessions on the other.
 */
internal interface SessionTlsServer {
    val port: Int
    val otherPort: Int

    suspend fun close()
}

/** Starts a [SessionTlsServer] speaking [version] only; it picks the first of [alpn] a client offers. */
internal expect suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String> = emptyList(),
): SessionTlsServer

/** Which reconnects this platform's TLS resumes. */
internal enum class Reconnects {
    Resumed,

    /** A session is offered once and a resumed TLS 1.2 connection is given no other. */
    ResumedEverySecondTime,

    /** The platform's public API offers no way to. */
    NotResumed,
}

internal expect fun reconnectsOver(version: TlsVersion): Reconnects
