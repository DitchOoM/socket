@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.trust

import com.ditchoom.buffer.ByteCount
import com.ditchoom.quic.KeyMaterialPart
import com.ditchoom.transport.PlatformDetail
import kotlin.time.Instant
import com.ditchoom.outcome.Value

/** A [PeerCertificate] could not be generated or presented; [failure] says why. */
class PeerCertificateException(
    val failure: PeerCertificateFailure,
    cause: Throwable? = null,
) : Exception(failure.description, cause)

/** Why [PeerCertificateException] was thrown. */
sealed interface PeerCertificateFailure {
    /** Human-readable summary; the exception's `message`. The structured fields are the API surface. */
    val description: String

    /** The platform could not generate a P-256 key pair. [detail] is the platform's own diagnostic. */
    @Value
    class KeyGenerationFailed(
        val detail: PlatformDetail,
    ) : PeerCertificateFailure {
        override val description get() = "ECDSA P-256 key generation failed" + detail.suffix()
    }

    /** The platform could not sign the certificate. [detail] is the platform's own diagnostic. */
    @Value
    class SigningFailed(
        val detail: PlatformDetail,
    ) : PeerCertificateFailure {
        override val description get() = "ECDSA P-256 signing failed" + detail.suffix()
    }

    /** The backend wrote [part] in the wrong shape ([actualBytes] bytes; see [KeyMaterialPart.expected]). */
    @Value
    class MalformedKeyMaterial(
        val part: KeyMaterialPart,
        val actualBytes: ByteCount,
    ) : PeerCertificateFailure {
        override val description get() = "Backend wrote a $actualBytes-byte ${part.name}, expected ${part.expected}"
    }

    /** [instant] lies outside the years X.509 can encode (1950 to 9999). */
    @Value
    class TimeNotEncodable(
        val instant: Instant,
    ) : PeerCertificateFailure {
        override val description get() = "$instant cannot be encoded as an X.509 time (years 1950..9999)"
    }

    /** The certificate was [closed][PeerCertificate.close], so its private key no longer exists. */
    data object Closed : PeerCertificateFailure {
        override val description get() = "PeerCertificate is closed; its private key has been wiped"
    }

    /** The PEM files for the TLS stack could not be written. [detail] is the platform's own diagnostic. */
    @Value
    class PemFilesFailed(
        val detail: PlatformDetail,
    ) : PeerCertificateFailure {
        override val description get() = "Writing the certificate and key PEM files failed" + detail.suffix()
    }
}
