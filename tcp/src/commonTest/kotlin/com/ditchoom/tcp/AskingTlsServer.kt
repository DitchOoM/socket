package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion

/** What a server had seen of a client's certificate when the connection ended. */
internal enum class ClientCertificateSeen { None, Presented }

/**
 * A loopback TLS server that asks every client for a certificate and takes any, or none. It presents the certificate of
 * [startTrustedNameServer] and answers the first bytes a connection sends with [HandshakeSeen.Full].
 */
internal interface AskingTlsServer {
    val port: Int

    /** What the server saw of the next connection to end, once it has: every byte the client sent was read by then. */
    suspend fun nextEnded(): ClientCertificateSeen

    suspend fun close()
}

/** Starts an [AskingTlsServer] speaking [version] only. */
internal expect suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer

/** Over which versions this platform offers a client certificate. */
internal enum class ClientCertificateOver {
    Tls12AndTls13,

    /** A connect with a client certificate to a server without TLS 1.3 fails with the server's `protocol_version` alert. */
    Tls13Only,
}

internal expect val clientCertificateOver: ClientCertificateOver
