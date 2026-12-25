package com.ditchoom.tcp

import com.ditchoom.tcp.testkit.contract.TlsHalfClose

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

    /**
     * What the server's TLS stack reports of the connection it served (the protocol it selected, or why the handshake failed),
     * as raw as it can be read, for a failure message. Read only once a test has failed.
     */
    suspend fun served(): String = "not read on this platform"

    /**
     * What this platform's TLS client reports of the negotiated protocol on [socket], as raw as a test can read it (absent, or its
     * octets), for a failure message. Read only once a test has failed.
     */
    fun clientSaw(socket: TcpConnection): String = "not read on this platform"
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

/** What a TLS client's [TcpConnection.closeWrite] does on this platform: Network.framework puts nothing on the wire. */
internal expect val tlsHalfClose: TlsHalfClose

/** Whether this platform's server and client identities must be PKCS#12 (Apple takes no PEM identity). */
internal val identitiesArePkcs12Only: Boolean get() = tlsServerEngine == TlsServerEngine.NetworkFramework

/** The TLS library under this platform's servers. */
internal enum class TlsServerEngine {
    /** The JDK's `SSLEngine`. */
    Jsse,

    /** Linux native, and Conscrypt on Android. */
    BoringSsl,

    /** Apple; BoringSSL under it. */
    NetworkFramework,

    /** Node. */
    OpenSsl,
}

internal expect val tlsServerEngine: TlsServerEngine
