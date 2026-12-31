package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Value
import kotlin.time.Duration
import kotlin.time.Instant

// What a TLS peer's or a trust store's refusal says, as typed parts: the payloads of the TransportFailure.Tls leaves.

/**
 * Why a peer's certificate chain was refused: a client refusing the server's ([TransportFailure.Tls.ServerCertificateRejected]), or a
 * server refusing the client's ([TransportFailure.Tls.ClientCertificateRejected]).
 */
sealed interface PeerCertificateRejection {
    val description: String

    /** The peer presented no certificate on a connection that was not resumed (a server that requires one found none). */
    data object NoPeerCertificate : PeerCertificateRejection {
        override val description get() = "The peer presented no certificate"
    }

    /** One certificate was larger than the [maxBytes] this client reads. */
    @Value
    class CertificateTooLarge(
        val sizeBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : PeerCertificateRejection {
        override val description get() = "A server certificate ($sizeBytes bytes) exceeds the $maxBytes-byte limit"
    }

    /** The chain was longer than the [maxCertificates] this client reads. */
    @Value
    class ChainTooLong(
        val maxCertificates: Int,
    ) : PeerCertificateRejection {
        override val description get() = "The server's certificate chain is longer than $maxCertificates certificates"
    }

    /** The platform trust store refused the chain for [serverName]. */
    @Value
    class UntrustedBySystem(
        val serverName: String,
        val failure: SystemTrustFailure,
    ) : PeerCertificateRejection {
        override val description get() = "The system trust store does not trust the certificate for $serverName: ${failure.description}"
    }

    /**
     * A verifier of the connection (the app's `ServerCertVerifier`, or the TLS stack with no portable reason) rejected the chain. Whose chain it
     * was, the failure that holds this says.
     */
    @Value
    class RejectedByVerifier(
        val reason: String,
    ) : PeerCertificateRejection {
        override val description get() = "The certificate verifier rejected the chain: $reason"
    }

    /**
     * The platform's chain verification refused the chain presented for [serverName]: [verdict] says why, [trustStore]
     * which roots it trusted, [chain] what the server sent.
     */
    @Value
    class ChainNotVerified(
        val serverName: String,
        val verdict: ChainVerdict,
        val trustStore: TrustStoreUsed,
        val chain: PresentedChain,
    ) : PeerCertificateRejection {
        override val description get() =
            "The certificate chain for $serverName was not verified: ${verdict.description}; trusted ${trustStore.description}; " +
                "presented ${chain.description}"

        override fun toString(): String = "ChainNotVerified($description)"
    }
}

/** Why a platform's chain verification refused a chain: [fault], portable, and [platformError], the platform's own. */
class ChainVerdict(
    val fault: ChainFault,
    val platformError: PlatformVerifyError,
) {
    val description: String get() = "${fault.description} (${platformError.description})"

    override fun equals(other: Any?): Boolean = other is ChainVerdict && other.fault == fault && other.platformError == platformError

    override fun hashCode(): Int = 31 * fault.hashCode() + platformError.hashCode()

    override fun toString(): String = "ChainVerdict($description)"
}

/** The portable reason a chain was refused. */
enum class ChainFault(
    val description: String,
) {
    /** No path from the chain to a root the trust store holds: an untrusted or self-signed root, or a missing intermediate. */
    UntrustedIssuer("no trusted issuer"),

    /** A certificate in the chain has expired. */
    Expired("a certificate has expired"),

    /** A certificate in the chain is not valid yet. */
    NotYetValid("a certificate is not valid yet"),

    /** The leaf does not name the host connected to. */
    NameMismatch("the certificate does not name the host"),

    /** Any other refusal; [ChainVerdict.platformError] names it. */
    Other("refused"),
}

/** A platform verifier's own error, for a log; branch on [ChainFault], not on this. */
sealed interface PlatformVerifyError {
    val description: String

    /** OpenSSL / BoringSSL: `SSL_get_verify_result`'s `X509_V_ERR_*` [code] and `X509_verify_cert_error_string`'s [text]. */
    @Value
    class X509(
        val code: Int,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "X509 verify error $code: ${peerTextForALog(text)}"

        override fun toString(): String = "X509($description)"
    }

    /** Apple: Security.framework's status [code] (an `errSec*` or `errSSL*` `OSStatus`) and its [text]. */
    @Value
    class SecTrust(
        val code: Int,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "OSStatus $code: ${peerTextForALog(text)}"

        override fun toString(): String = "SecTrust($description)"
    }

    /** The JVM's and Android's JSSE: the [reason] the certification path was refused (`CertPathValidatorException.Reason`, or the failing exception's name) and its [text]. */
    @Value
    class CertPath(
        val reason: String,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "certification path $reason: ${peerTextForALog(text)}"

        override fun toString(): String = "CertPath($description)"
    }
}

/** Which roots a refused chain was checked against. */
sealed interface TrustStoreUsed {
    val description: String

    /** A CA [file], loaded at once ([roots] certificates), and the hashed [directory] beside it, read on demand. */
    @Value
    class CaFile(
        val file: FilePath,
        val directory: FilePath,
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "$file ($roots roots) and $directory"
    }

    /** A Java key store [file] (`javax.net.ssl.trustStore`, or the JDK's `cacerts`), read at once: [roots] trusted certificates. */
    @Value
    class KeyStoreFile(
        val file: FilePath,
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "$file ($roots roots)"
    }

    /** A Java key store [file] that could not be read, so its roots were not counted. */
    @Value
    class UnreadableKeyStoreFile(
        val file: FilePath,
    ) : TrustStoreUsed {
        override val description get() = "$file (unreadable)"
    }

    /** The TLS library's compiled-in default paths, holding [roots] certificates once loaded. */
    @Value
    class DefaultPaths(
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "the TLS library's default paths ($roots roots)"
    }

    /** The operating system's own trust settings (Apple's keychain anchors). */
    data object SystemAnchors : TrustStoreUsed {
        override val description get() = "the system's trust settings"
    }

    /** Only the certificates the application supplied (`ClientTrust.Anchors`); the host's own roots were not consulted. */
    data object SuppliedAnchors : TrustStoreUsed {
        override val description get() = "the anchors the application supplied"
    }

    /** The certificates the application supplied, beside the system's own (`TrustedRoots.systemAnd`). */
    data object SystemAndSupplied : TrustStoreUsed {
        override val description get() = "the system's trust settings and the anchors the application supplied"
    }

    /** The platform did not say. */
    data object NotReported : TrustStoreUsed {
        override val description get() = "roots the platform did not report"
    }
}

/** The chain a server presented, as far as the platform reports it. */
sealed interface PresentedChain {
    val description: String

    /** The [certificates] the server sent, leaf first. */
    @Value
    class Certificates(
        val certificates: List<PresentedCertificate>,
    ) : PresentedChain {
        override val description get() = certificates.joinToString(prefix = "[", postfix = "]") { it.description }
    }

    /** The platform did not keep the chain. */
    data object NotReported : PresentedChain {
        override val description get() = "a chain the platform did not report"
    }
}

/** One presented certificate's [subject] and [issuer], as the peer wrote them. Names only: no key material. [description] is fit for a log. */
class PresentedCertificate(
    val subject: String,
    val issuer: String,
) {
    val description: String get() = "${peerTextForALog(subject)} issued by ${peerTextForALog(issuer)}"

    override fun equals(other: Any?): Boolean = other is PresentedCertificate && other.subject == subject && other.issuer == issuer

    override fun hashCode(): Int = 31 * subject.hashCode() + issuer.hashCode()

    override fun toString(): String = description
}

/** How a platform trust store (Security.framework's `SecTrust`) refused a chain. */
sealed interface SystemTrustFailure {
    val description: String

    /** Certificate [index] could not be copied into platform memory. */
    @Value
    class CopyFailed(
        val index: Int,
    ) : SystemTrustFailure {
        override val description get() = "certificate $index could not be copied"
    }

    /** The platform could not take certificate [index] as a DER X.509 certificate. */
    @Value
    class UnreadableCertificate(
        val index: Int,
    ) : SystemTrustFailure {
        override val description get() = "certificate $index is not a DER X.509 certificate"
    }

    /** The trust object could not be created; [osStatus] is the platform's status code. */
    @Value
    class TrustCreationFailed(
        val osStatus: Int,
    ) : SystemTrustFailure {
        override val description get() = "trust evaluation could not start (OSStatus $osStatus)"
    }

    /** Evaluation refused the chain with platform error [code] (a `CFError` code); [platformDescription] is its text. */
    @Value
    class Refused(
        val code: Long,
        val platformDescription: String,
    ) : SystemTrustFailure {
        override val description get() = "${peerTextForALog(platformDescription)} (CFError $code)"

        override fun toString(): String = "Refused($description)"
    }

    /** Evaluation refused the chain without reporting an error. */
    data object RefusedWithoutError : SystemTrustFailure {
        override val description get() = "evaluation refused the chain"
    }
}

/**
 * Why [TransportFailure.Tls.CertificateHashPinning] rejected the peer. Sealed so each case carries case-specific data
 * and callers can branch exhaustively; new cases extend the hierarchy where they need to.
 */
sealed interface CertificateHashPinningFailure {
    /** Human-readable summary; the exception's `message`. The structured fields are the API surface. */
    val description: String

    /** The peer presented no leaf certificate to verify against the pins. */
    data object NoPeerCertificate : CertificateHashPinningFailure {
        override val description get() = "Peer presented no leaf certificate to match against serverCertificateHashes"
    }

    /**
     * A leaf certificate was presented and hashed, but its digest matched none of the [pinnedCount]
     * pinned hashes. [computedLeafHash] is the algorithm-prefixed hex of the leaf the server actually
     * presented (e.g. `"sha-256:3e7b…"`) — the value to add to `serverCertificateHashes` to accept it.
     */
    @Value
    class HashMismatch(
        val pinnedCount: Int,
        val computedLeafHash: String,
    ) : CertificateHashPinningFailure {
        override val description get() =
            "Server leaf certificate ($computedLeafHash) matched none of the $pinnedCount pinned serverCertificateHashes"
    }

    /**
     * The peer's leaf certificate DER ([sizeBytes]) exceeded the maximum the backend will read
     * ([maxBytes]), so it could not be hashed. A fail-closed guard of the quiche backend.
     */
    @Value
    class CertificateTooLarge(
        val sizeBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : CertificateHashPinningFailure {
        override val description get() = "Peer leaf certificate ($sizeBytes bytes) exceeds the $maxBytes-byte limit for hash pinning"
    }

    // --- W3C serverCertificateHashes certificate constraints (checked once the hash matches) ---
    // These mirror what a browser additionally requires of a `serverCertificateHashes` leaf, so native
    // accepts exactly the certificates a browser would.

    /**
     * The pinned leaf's validity period ([validity], notAfter − notBefore) exceeds the W3C
     * `serverCertificateHashes` maximum ([maxValidity], 14 days).
     */
    @Value
    class ValidityPeriodTooLong(
        val validity: Duration,
        val maxValidity: Duration,
    ) : CertificateHashPinningFailure {
        override val description get() =
            "Pinned leaf certificate validity ($validity) exceeds the serverCertificateHashes maximum ($maxValidity)"
    }

    /**
     * The current time [now] is outside the pinned leaf's validity window [notBefore]..[notAfter] — the
     * certificate is expired or not yet valid.
     */
    @Value
    class NotTemporallyValid(
        val notBefore: Instant,
        val notAfter: Instant,
        val now: Instant,
    ) : CertificateHashPinningFailure {
        override val description get() = "Pinned leaf certificate is not valid at $now (valid $notBefore .. $notAfter)"
    }

    /**
     * The pinned leaf's public key is not the W3C-required ECDSA P-256 (secp256r1). [detail] describes
     * what was found (e.g. the algorithm/curve OID).
     */
    @Value
    class UnsupportedPublicKey(
        val detail: String,
    ) : CertificateHashPinningFailure {
        override val description get() = "Pinned leaf certificate public key is not ECDSA P-256: $detail"
    }

    /**
     * The leaf certificate matched a pin but its DER could not be parsed to extract the W3C constraint
     * fields (validity / public key) — so the constraints could not be checked. Should be unreachable
     * (the leaf was already read and hashed), but the verifier fails closed rather than skip the
     * constraints. [detail] describes the parse error.
     */
    @Value
    class CertificateParseFailed(
        val detail: String,
    ) : CertificateHashPinningFailure {
        override val description get() = "Pinned leaf certificate matched a pin but could not be parsed to check W3C constraints: $detail"
    }
}
