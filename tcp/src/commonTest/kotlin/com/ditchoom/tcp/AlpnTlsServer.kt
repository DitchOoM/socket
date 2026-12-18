package com.ditchoom.tcp

/** What a test TLS server does with a client's ALPN offer. */
internal sealed interface ServerAlpn {
    /** Picks the first of [protocols] the client offered; a client offering none of them gets `no_application_protocol`. */
    class Supports(
        val protocols: List<String>,
    ) : ServerAlpn

    /** Implements no ALPN: the offer is ignored. */
    data object Absent : ServerAlpn
}

/**
 * A loopback TLS server that echoes what it reads, presenting [AlpnTestCertificate]. Once it read the client's end
 * (close_notify) it writes [TLS_SERVER_TRAILER], then closes: a client that half-closed reads it.
 */
internal interface AlpnTlsServer {
    val port: Int

    suspend fun close()
}

/** What an [AlpnTlsServer] writes after the client's end. */
internal const val TLS_SERVER_TRAILER = "|end"

/** When an [AlpnTlsServer] ends its connection: close_notify, then a FIN. */
internal enum class ServerEnds { AfterTheClient, AfterTheFirstEcho }

/** Starts an [AlpnTlsServer] on `127.0.0.1`; throws [UnsupportedOperationException] where no TCP server can run. */
internal expect suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds = ServerEnds.AfterTheClient,
): AlpnTlsServer

/** What this platform's TLS says of a connection that ended without close_notify. */
internal enum class TlsTruncation { Reported, LooksLikeAnEnd }

internal expect val tlsTruncation: TlsTruncation

/** What a TLS client's [shutdownWrite] answers on this platform: Network.framework cannot read on after one. */
internal expect val tlsWriteShutdown: WriteShutdown

/** Whether this platform's server and client identities must be PKCS#12 (Apple takes no PEM identity). */
internal expect val identitiesArePkcs12Only: Boolean

/** Whether closing a server ends the connections it accepted: Node destroys them with the server, every other platform keeps them. */
internal expect val serverCloseEndsAccepted: Boolean
