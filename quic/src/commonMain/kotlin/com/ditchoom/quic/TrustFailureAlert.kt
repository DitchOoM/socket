package com.ditchoom.quic

import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure

/** The TLS alert (RFC 8446 §6.2) a refused server is closed with: `certificate_unknown` for the trust store, else `bad_certificate`. */
@InternalQuicApi val TrustFailure.tlsAlert: Int
    get() =
        when (this) {
            is TrustFailure.Hash, is TrustFailure.Key -> TLS_BAD_CERTIFICATE
            is TrustFailure.Alerted -> alert.number
            is TrustFailure.Chain ->
                when (rejection) {
                    is PeerCertificateRejection.UntrustedBySystem,
                    is PeerCertificateRejection.ChainNotVerified,
                    -> TLS_CERTIFICATE_UNKNOWN
                    is PeerCertificateRejection.NoPeerCertificate,
                    is PeerCertificateRejection.CertificateTooLarge,
                    is PeerCertificateRejection.ChainTooLong,
                    is PeerCertificateRejection.RejectedByVerifier,
                    -> TLS_BAD_CERTIFICATE
                }
        }

/** TLS `bad_certificate` (RFC 8446 §6.2). */
private const val TLS_BAD_CERTIFICATE = 42

/** TLS `certificate_unknown` (RFC 8446 §6.2). */
private const val TLS_CERTIFICATE_UNKNOWN = 46
