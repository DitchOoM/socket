package com.ditchoom.socket.tcp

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

/** A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1`, valid until 2126, and its PKCS#8 key. */
internal object AlpnTestCertificate {
    val CERT_PEM: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBizCCATKgAwIBAgIUAsHGm2S5ywcDtU7LVazCE+b9zQcwCgYIKoZIzj0EAwIw
        FDESMBAGA1UEAwwJbG9jYWxob3N0MCAXDTI2MTIwNjEyMTAwMloYDzIxMjYxMTEy
        MTIxMDAyWjAUMRIwEAYDVQQDDAlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjO
        PQMBBwNCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAuuQtoN6uEy55VcUofzvuFqPo5
        KD018qsgEzSspIFEQFL+wGkuGZJBAAkHo2AwXjAdBgNVHQ4EFgQUN+DYPzdaxkSV
        yOzap9CEU11ti4QwDwYDVR0TAQH/BAUwAwEB/zAsBgNVHREEJTAjgglsb2NhbGhv
        c3SHBH8AAAGHEAAAAAAAAAAAAAAAAAAAAAEwCgYIKoZIzj0EAwIDRwAwRAIgfwn4
        7383uuUGSKMeX28nMQkih3Qeid8d+yh1i3XuxcYCIEHWYgmmfVEozJBXh5A/opsD
        qTYNMe9Avp9rY5vSehmp
        -----END CERTIFICATE-----
        """.trimIndent()

    val KEY_PEM: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgqAbAQSpAXBNX039Y
        EJYGyk/2hj9jxEaNPJW0fJTPiTehRANCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAu
        uQtoN6uEy55VcUofzvuFqPo5KD018qsgEzSspIFEQFL+wGkuGZJBAAkH
        -----END PRIVATE KEY-----
        """.trimIndent()
}

/** What a TLS client's [shutdownWrite] answers on this platform: Network.framework cannot read on after one. */
internal expect val tlsWriteShutdown: WriteShutdown
