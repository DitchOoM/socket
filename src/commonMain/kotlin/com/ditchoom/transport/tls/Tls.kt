package com.ditchoom.transport.tls

import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException

/**
 * What TLS a connection carries: [Negotiated] once its handshake completed, [None] for plaintext. A connect whose
 * config has [TransportConfig.withTls] answers only after the handshake, so its socket is always [Negotiated].
 *
 * ```kotlin given="socket: TcpConnection, log: (String) -> Unit"
 * when (val t = socket.tls) {
 *     is Tls.Negotiated -> log("TLS ${t.version}, ALPN ${t.alpn}, resumption ${t.resumption}")
 *     Tls.None -> log("plaintext")
 * }
 * ```
 */
sealed interface Tls {
    /**
     * The handshake settled [alpn], the answer to the config's offer, and the protocol [version]; [resumption] says whether
     * it resumed an earlier session, and from what, as far as the platform tells.
     */
    @Value
    class Negotiated
        @InternalSocketApi
        constructor(
            val alpn: ProtocolNegotiation,
            val version: TlsVersion,
            val resumption: TlsResumption,
            private val peer: PeerCertificatesHeld = PeerCertificatesHeld.NotReported,
        ) : Tls {
            /**
             * The certificates the peer presented, handed over **once**: a client's, on a connection a server accepted with
             * `TlsServerConfig.clientAuth`. The chain is a few KiB, so the connection keeps it only until this is asked; from then on it is the
             * caller's, and asking again answers [PeerCertificates.NoLongerHeld]. Safe from any thread: of two that ask at once, one gets it.
             * A connection that closes lets go of a chain nobody took.
             */
            fun takePeerCertificates(): PeerCertificates = peer.take()

            override fun toString(): String = "Negotiated(alpn=$alpn, version=$version, resumption=$resumption)"
        }

    /** No TLS: the connection is plaintext. */
    data object None : Tls
}

/**
 * Whether a client's TLS handshake resumed a session an earlier connection made, and from what. Resuming skips the
 * server's certificate and a round of key exchange; the session was checked when it was made.
 */
sealed interface TlsResumption {
    /** A full handshake: no earlier session was resumed. */
    data object Full : TlsResumption

    /** Resumed from a ticket the server issued: a TLS 1.3 pre-shared key (RFC 8446 §2.2), or a TLS 1.2 ticket (RFC 5077). */
    data object Ticket : TlsResumption

    /** Resumed from a session id the server kept (TLS 1.2 and earlier, RFC 5246 §7.3). */
    data object SessionId : TlsResumption

    /** Resumed; the platform does not say whether from a ticket or a session id: JSSE under TLS 1.2. */
    data object Resumed : TlsResumption

    /** The platform does not say whether the handshake resumed: Network.framework on Apple. */
    data object Unreported : TlsResumption
}

/** How the client's ALPN offer (`TlsConfig.applicationProtocols`) was answered (RFC 7301). */
sealed interface ProtocolNegotiation {
    /** The server picked [protocol], one of those offered. */
    @Value
    class Agreed(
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

    companion object {
        /** The version whose wire code is [wire]; a code no TLS version has fails the handshake. */
        @InternalSocketApi
        fun ofWire(wire: Int): TlsVersion =
            entries.firstOrNull { it.wire == wire }
                ?: throw TransportException(TlsFault.NotATlsWireVersion(wire))
    }
}
