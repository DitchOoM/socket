package com.ditchoom.socket.quic

import com.ditchoom.socket.CertificateHashPinningFailure
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.quic.trust.ServerCertVerifier

/** Why a client refused its server's certificate once the handshake completed. */
sealed interface ServerCertificateRefusal {
    /** A [QuicOptions.serverCertificateHashes] pin, or the W3C constraints on the pinned leaf, refused it as [failure] says. */
    data class Pin(
        val failure: CertificateHashPinningFailure,
    ) : ServerCertificateRefusal

    /** The platform's trust store, or a [ServerCertVerifier], refused the chain as [rejection] says. */
    data class Chain(
        val rejection: ServerCertificateRejection,
    ) : ServerCertificateRefusal
}

/** The TLS alert (RFC 8446 §6.2) the refused server is closed with: `certificate_unknown` for the trust store, else `bad_certificate`. */
val ServerCertificateRefusal.tlsAlert: Int
    get() =
        when (this) {
            is ServerCertificateRefusal.Pin -> TLS_BAD_CERTIFICATE
            is ServerCertificateRefusal.Chain ->
                when (rejection) {
                    is ServerCertificateRejection.UntrustedBySystem,
                    is ServerCertificateRejection.ChainNotVerified,
                    -> TLS_CERTIFICATE_UNKNOWN
                    is ServerCertificateRejection.NoPeerCertificate,
                    is ServerCertificateRejection.CertificateTooLarge,
                    is ServerCertificateRejection.ChainTooLong,
                    is ServerCertificateRejection.RejectedByVerifier,
                    -> TLS_BAD_CERTIFICATE
                }
        }

/** TLS `bad_certificate` (RFC 8446 §6.2). */
private const val TLS_BAD_CERTIFICATE = 42

/** TLS `certificate_unknown` (RFC 8446 §6.2). */
private const val TLS_CERTIFICATE_UNKNOWN = 46
