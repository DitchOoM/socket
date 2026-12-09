package com.ditchoom.socket

/**
 * What TLS a connection carries: [Negotiated] once its handshake completed, [None] for plaintext. A connect whose
 * config has [TransportConfig.withTls] answers only after the handshake, so its socket is always [Negotiated].
 *
 * ```
 * when (val t = socket.tls) {
 *     is Tls.Negotiated -> log("TLS ${t.version}, ALPN ${t.alpn}")
 *     Tls.None -> log("plaintext")
 * }
 * ```
 */
sealed interface Tls {
    /** The handshake settled [alpn], the answer to the config's offer, and the protocol [version]. */
    @ConsistentCopyVisibility
    data class Negotiated internal constructor(
        val alpn: ProtocolNegotiation,
        val version: TlsVersion,
    ) : Tls

    /** No TLS: the connection is plaintext. */
    data object None : Tls
}

/** How the client's ALPN offer ([TlsConfig.applicationProtocols]) was answered (RFC 7301). */
sealed interface ProtocolNegotiation {
    /** The server picked [protocol], one of those offered. */
    data class Agreed(
        val protocol: ApplicationProtocol,
    ) : ProtocolNegotiation

    /** Protocols were offered and the server picked none: it does not implement ALPN, or ignored the offer. */
    data object NotNegotiated : ProtocolNegotiation

    /** The config offered no protocol, so the handshake carried no ALPN extension. */
    data object NotOffered : ProtocolNegotiation

    /**
     * The platform cannot offer one, so the handshake carried no ALPN extension: Android 9 (API 28), whose
     * `SSLEngine` gained ALPN in API 29.
     */
    data object UnsupportedByPlatform : ProtocolNegotiation
}

/** A TLS protocol version, by its [wire] code (RFC 8446 §4.2.1). */
enum class TlsVersion(
    val wire: Int,
) {
    Tls10(0x0301),
    Tls11(0x0302),
    Tls12(0x0303),
    Tls13(0x0304),
    ;

    internal companion object {
        /** The version whose wire code is [wire]; a code no TLS version has fails the handshake. */
        fun ofWire(wire: Int): TlsVersion =
            entries.firstOrNull { it.wire == wire }
                ?: throw SSLProtocolException("The handshake settled on wire version 0x${wire.toString(16)}, which is not TLS")
    }
}

/** The answer to this config's offer when the server picked none. */
internal fun TlsConfig.noneAgreed(): ProtocolNegotiation =
    if (applicationProtocols.isEmpty()) ProtocolNegotiation.NotOffered else ProtocolNegotiation.NotNegotiated

/**
 * The answer to this config's offer when the server picked [picked], a name in the form [naming] gives an offered
 * protocol; a name that was not offered fails the handshake.
 */
internal fun TlsConfig.agreedOn(
    picked: String,
    naming: (ApplicationProtocol) -> String = ApplicationProtocol::name,
): ProtocolNegotiation.Agreed =
    applicationProtocols.firstOrNull { naming(it) == picked }?.let { ProtocolNegotiation.Agreed(it) }
        ?: throw SSLProtocolException("The server picked an application protocol that was not offered: $applicationProtocols")
