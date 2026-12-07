package com.ditchoom.socket

import com.ditchoom.buffer.flow.ByteSinkStalledException
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Sealed hierarchy for all socket errors.
 *
 * On JVM/Android, extends `java.io.IOException` via [PlatformIOException] so that
 * `catch (e: IOException)` catches socket errors (matching Java's convention).
 *
 * ```
 * sealed SocketException : PlatformIOException (IOException on JVM, Exception elsewhere)
 * ├── SocketClosedException              — connection is gone
 * │   ├── ConnectionResetException       — peer sent RST (ECONNRESET)
 * │   ├── BrokenPipeException            — wrote to closed peer (EPIPE)
 * │   └── EndOfStreamException           — clean EOF (bytesRead ≤ 0)
 * ├── SocketConnectionException          — failed to establish connection   (ConnectionFailure)
 * │   ├── Refused                        — ECONNREFUSED
 * │   ├── NetworkUnreachable             — ENETUNREACH
 * │   ├── HostUnreachable                — EHOSTUNREACH
 * │   └── Other(reason)                  — any other typed reason (e.g. OutOfMemory)
 * ├── SocketUnknownHostException         — DNS resolution failed            (ConnectionFailure)
 * ├── SocketTimeoutException             — connect / read / write timeout   (ConnectionFailure)
 * ├── SocketIOException                  — generic I/O error (catch-all)
 * ├── SocketWriteStalledException        — sink reported no progress with bytes pending
 * └── sealed SSLSocketException          — TLS/SSL errors                   (ConnectionFailure)
 *     ├── SSLHandshakeFailedException    — certificate / handshake failure
 *     ├── NoApplicationProtocolException — the server refused every offered ALPN protocol
 *     └── SSLProtocolException           — other TLS protocol errors
 * ```
 *
 * Establishment/handshake failures additionally implement [ConnectionFailure], exposing an exhaustive,
 * platform-neutral [ConnectionFailureReason] (`reason`) as the portable discriminator.
 */
sealed class SocketException(
    override val message: String,
    override val cause: Throwable? = null,
) : PlatformIOException(message, cause)

// ──────────────────────────────────────────────────────────────────────
// Connection closed / lost
// ──────────────────────────────────────────────────────────────────────

/**
 * The connection is gone — closed locally, by the peer, or due to a broken pipe / reset.
 *
 * Catch this type to handle any "connection lost" scenario uniformly.
 * Use the subtypes for finer discrimination.
 *
 * `abstract` rather than `sealed` so protocol layers built on top of this library (e.g. the QUIC
 * module's `QuicCloseException`, which carries a structured `QuicError`) can extend it from another
 * module and still be caught uniformly via `catch (e: SocketClosedException)`. No code relies on
 * exhaustive `when` over the subtypes — classification uses `is` checks plus an `else`.
 */
abstract class SocketClosedException(
    override val message: String,
    override val cause: Throwable? = null,
) : SocketException(message, cause) {
    /** Generic close — reason unknown or not categorized. */
    class General(
        message: String,
        cause: Throwable? = null,
    ) : SocketClosedException(message, cause)

    /** Peer sent RST (ECONNRESET / ECONNABORTED). */
    class ConnectionReset(
        message: String,
        cause: Throwable? = null,
    ) : SocketClosedException(message, cause)

    /** Wrote to a peer that already closed its end (EPIPE). */
    class BrokenPipe(
        message: String,
        cause: Throwable? = null,
    ) : SocketClosedException(message, cause)

    /** Clean EOF — peer closed the connection gracefully (bytesRead ≤ 0). */
    class EndOfStream(
        message: String = "Connection closed by peer",
        cause: Throwable? = null,
    ) : SocketClosedException(message, cause)
}

// ──────────────────────────────────────────────────────────────────────
// Connection establishment failed
// ──────────────────────────────────────────────────────────────────────

/**
 * Failed to establish a connection to the remote host.
 *
 * Catch this type to handle any "could not connect" scenario.
 * Use the sealed subtypes for finer discrimination.
 */
sealed class SocketConnectionException(
    override val message: String,
    override val cause: Throwable? = null,
) : SocketException(message, cause),
    ConnectionFailure {
    /**
     * The remote host actively refused the connection (ECONNREFUSED).
     *
     * [platformError] is retained as **non-discriminating diagnostic detail** only — it is
     * the raw platform string, which varies per platform/version. Branch on [reason], never on it.
     */
    class Refused(
        val host: String?,
        val port: Int,
        cause: Throwable? = null,
        val platformError: String? = null,
    ) : SocketConnectionException(
            "Connection refused: $host:$port${if (platformError != null) " ($platformError)" else ""}",
            cause,
        ) {
        override val reason: ConnectionFailureReason get() = ConnectionFailureReason.Refused
    }

    /** No route to the destination network (ENETUNREACH). */
    class NetworkUnreachable(
        message: String,
        cause: Throwable? = null,
    ) : SocketConnectionException(message, cause) {
        override val reason: ConnectionFailureReason get() = ConnectionFailureReason.NetworkUnreachable
    }

    /** No route to the destination host (EHOSTUNREACH). */
    class HostUnreachable(
        message: String,
        cause: Throwable? = null,
    ) : SocketConnectionException(message, cause) {
        override val reason: ConnectionFailureReason get() = ConnectionFailureReason.HostUnreachable
    }

    /**
     * A connection-establishment failure whose cause is [reason] but which has no dedicated named
     * subtype — e.g. [ConnectionFailureReason.OutOfMemory]. The escape hatch that lets every platform
     * mapper produce any exhaustive [ConnectionFailureReason] while keeping the common
     * failures ([Refused] / [NetworkUnreachable] / [HostUnreachable]) as ergonomic named types.
     */
    class Other(
        override val reason: ConnectionFailureReason,
        message: String,
        cause: Throwable? = null,
    ) : SocketConnectionException(message, cause)
}

// ──────────────────────────────────────────────────────────────────────
// DNS
// ──────────────────────────────────────────────────────────────────────

/**
 * DNS resolution failed for the given hostname.
 */
class SocketUnknownHostException(
    val hostname: String?,
    extraMessage: String = "",
    override val cause: Throwable? = null,
) : SocketException(
        "Failed to get a socket address for hostname: $hostname${if (extraMessage.isNotEmpty()) "\r\n$extraMessage" else ""}",
        cause,
    ),
    ConnectionFailure {
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.UnknownHost
}

// ──────────────────────────────────────────────────────────────────────
// Timeout
// ──────────────────────────────────────────────────────────────────────

/**
 * Exhaustive, allocation-free description of *what* timed out — the structured source of truth for a
 * [SocketTimeoutException]. Callers pattern-match on the variant (`when (e.context)`) instead of
 * parsing a message string; the human-readable [SocketTimeoutException.message] is *derived* from
 * this on demand, so no string is allocated on the throw path (only if something reads `.message`,
 * e.g. a logger). This is the timeout-half of the "model error causes as sealed types, not free-form
 * strings" direction — [Platform] is the explicit quarantine for the one case where a platform
 * primitive handed us only text (an errno/JDK message) with no structured detail to recover.
 */
sealed interface TimeoutContext {
    /** Human-readable rendering, built lazily by [SocketTimeoutException.message]. */
    fun describe(): String

    /**
     * The connect handshake exceeded [deadline]. [host] is `null` only when connecting by raw
     * address (no hostname) — a genuine absence, not an "unknown deadline" sentinel.
     */
    data class Connect(
        val deadline: Duration,
        val host: String?,
        val port: Int,
    ) : TimeoutContext {
        override fun describe(): String = "Connection to ${host ?: "?"}:$port timed out after $deadline"
    }

    /** A read exceeded [deadline] (the `ReadPolicy.Bounded` contract). */
    data class Read(
        val deadline: Duration,
    ) : TimeoutContext {
        override fun describe(): String = "Read timed out after $deadline"
    }

    /** A write exceeded [deadline]. */
    data class Write(
        val deadline: Duration,
    ) : TimeoutContext {
        override fun describe(): String = "Write timed out after $deadline"
    }

    /**
     * Opening a stream waited [deadline] for the peer to allow another one (a multiplexed transport
     * whose peer limits how many streams may be open at once, such as QUIC's MAX_STREAMS). Nothing was
     * created: the connection is still usable and a later open may succeed.
     */
    data class StreamOpen(
        val deadline: Duration,
    ) : TimeoutContext {
        override fun describe(): String = "Stream open timed out after $deadline waiting for the peer's stream limit"
    }

    /**
     * A timeout surfaced by a platform primitive that gave us only a string (an errno description,
     * a JDK exception message, the NIO selector) with no structured operation or deadline to
     * recover. This is a *distinct variant* — not a null deadline on the typed ones — so "we have
     * no structured detail" can never be confused with "the deadline happens to be absent". It
     * quarantines the unavoidable platform-string leak in one named place.
     */
    data class Platform(
        val detail: String,
    ) : TimeoutContext {
        override fun describe(): String = detail
    }
}

/**
 * A socket operation timed out (connect / read / write). The typed [context] is the source of truth;
 * [message] is derived from it lazily (see [TimeoutContext]). [host] / [port] remain first-class so
 * mappers that know the endpoint can carry it regardless of the [context] variant.
 */
class SocketTimeoutException(
    val context: TimeoutContext,
    /**
     * Whether this process stalled around the timeout, so it was not (only) the network's silence; see [LocalStall].
     */
    val localStall: LocalStall,
    val host: String? = null,
    val port: Int = -1,
    override val cause: Throwable? = null,
) : SocketException("", cause),
    ConnectionFailure {
    /**
     * Back-compat / platform-boundary convenience: wrap a bare string as [TimeoutContext.Platform].
     * Prefer the [context]-taking primary constructor with a typed [TimeoutContext] variant wherever
     * the operation and deadline are known (read/write/connect paths we own).
     */
    constructor(
        message: String,
        localStall: LocalStall,
        host: String? = null,
        port: Int = -1,
        cause: Throwable? = null,
    ) : this(TimeoutContext.Platform(message), localStall, host, port, cause)

    // Derived lazily from the typed context — no string is allocated unless `.message` is read.
    override val message: String get() = context.describe()
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.Timeout
}

// ──────────────────────────────────────────────────────────────────────
// Generic I/O
// ──────────────────────────────────────────────────────────────────────

/**
 * A socket I/O error that doesn't fit a more specific category.
 * This is the catch-all for unexpected or uncategorized errors.
 */
class SocketIOException(
    override val message: String,
    override val cause: Throwable? = null,
) : SocketException(message, cause)

/**
 * A [ByteSink][com.ditchoom.buffer.flow.ByteSink] reported **no progress** while bytes were still
 * pending, so a write that must complete in full cannot make headway.
 *
 * Socket's face of buffer's [ByteSinkStalledException][com.ditchoom.buffer.flow.ByteSinkStalledException],
 * which is what the shared `writeFully` loop actually raises and which is carried here as [cause]. The
 * loop is not reimplemented — only the error taxonomy is, and that genuinely belongs to this layer:
 * this file's contract is "all socket errors", and on JVM/Android that is load-bearing, because
 * [SocketException] is an `IOException` and consumers are told `catch (e: IOException)` covers this
 * library. Buffer's type is an `IllegalStateException`, so letting it escape a socket API would leave
 * a hole in exactly the convention the header promises.
 *
 * A stalled sink is a sink CONTRACT violation, not a network condition: back-pressure is expected to
 * block inside `write` (or park and retry, as the QUIC driver does) and then report at least one byte.
 * A sink that instead returns zero forever leaves a caller looping with nothing to do — and returning
 * early would silently truncate the frame, which for a self-framing codec is corruption rather than
 * loss (the peer keeps reading to the already-declared length and consumes whatever follows).
 *
 * Deliberately **not** a [ConnectionFailure]: the peer and the network are fine, the sink is broken, so
 * there is nothing here to retry or fall back over. Carries the counts as typed fields ([accepted] /
 * [pending]) rather than only a message, so a caller can discriminate without parsing text.
 */
class SocketWriteStalledException(
    /**
     * The sink-contract violation being reported, and the single source of truth for the counts.
     *
     * Typed and non-null rather than a `Throwable?`: this exception exists only to re-home that one
     * exception into this family, so there is no second way to construct it and no state where the
     * counts disagree with the cause they came from.
     */
    val stall: ByteSinkStalledException,
) : SocketException(
        "stream sink accepted ${stall.accepted} bytes with ${stall.pending} still pending; cannot " +
            "complete the write without truncating the frame",
        stall,
    ) {
    /** Bytes the sink accepted on the call that made no progress (zero, or a defensive negative). */
    val accepted: Int get() = stall.accepted

    /** Bytes still waiting to be written when the sink stalled. */
    val pending: Int get() = stall.pending
}

/**
 * A `CodecConnection` configured with `OverflowPolicy.Fail` was asked to send while its outbound queue
 * was full.
 *
 * Not a transport failure: the connection is healthy and the peer may be perfectly fine — this reports
 * that *this* sender is producing faster than the peer is draining, at a connection whose caller asked
 * to be told rather than to shed or to wait. The message was not queued and did not reach the wire, so
 * the caller still owns it.
 */
class OutboundQueueFullException(
    /** The configured `outboundCapacity` that was reached. Carried so a caller can log or resize. */
    val capacity: Int,
) : SocketException(
        "outbound queue is full at capacity $capacity; the message was not queued. The peer is " +
            "draining slower than this sender is producing, and this connection's OverflowPolicy is " +
            "Fail — choose DropOldest/DropNewest to shed, or Suspend to apply back-pressure.",
    )

// ──────────────────────────────────────────────────────────────────────
// TLS / SSL
// ──────────────────────────────────────────────────────────────────────

/**
 * Base class for TLS/SSL errors.
 */
sealed class SSLSocketException(
    message: String,
    cause: Throwable? = null,
) : SocketException(message, cause),
    ConnectionFailure

/**
 * The TLS handshake failed (certificate validation, protocol mismatch, etc.).
 *
 * [reason] defaults to [ConnectionFailureReason.TlsHandshake]; a mapper that can tell the failure was
 * specifically a certificate rejection passes [ConnectionFailureReason.TlsBadCertificate].
 */
class SSLHandshakeFailedException(
    message: String,
    cause: Throwable? = null,
    override val reason: ConnectionFailureReason = ConnectionFailureReason.TlsHandshake,
) : SSLSocketException(message, cause) {
    constructor(source: Exception) : this(source.message ?: "Failed to complete SSL handshake", source)
}

/**
 * A TLS/SSL protocol error that is not a handshake failure (e.g. TLS attempted against a plaintext peer).
 */
class SSLProtocolException(
    message: String,
    cause: Throwable? = null,
    override val reason: ConnectionFailureReason = ConnectionFailureReason.TlsProtocolMismatch,
) : SSLSocketException(message, cause)

/**
 * The server answered the ALPN offer with a `no_application_protocol` alert (RFC 7301 §3.2): it speaks none of
 * [offered]. Retrying with the same offer fails the same way.
 */
class NoApplicationProtocolException(
    val offered: List<ApplicationProtocol>,
    cause: Throwable? = null,
) : SSLSocketException("The server accepts none of the offered application protocols $offered", cause) {
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsNoApplicationProtocol
}

/**
 * Leaf-certificate hash pinning (W3C `serverCertificateHashes`) rejected the peer. Thrown by the quiche
 * backend on every platform with QUIC, Apple included, after the handshake, so callers handle one type
 * with a structured [failure] instead of parsing a message string.
 *
 * A subtype of [SSLSocketException], so it is caught uniformly via `catch (e: SSLSocketException)` /
 * `catch (e: SocketException)` / `catch (e: IOException)` (JVM/Android), while [failure] is a sealed type
 * a `when` discriminates exhaustively — each case carrying its own detail.
 */
class CertificateHashPinningException(
    val failure: CertificateHashPinningFailure,
    cause: Throwable? = null,
) : SSLSocketException(failure.description, cause) {
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsBadCertificate
}

/**
 * A client refused the server's certificate chain, for [rejection]: a QUIC client before the connection is handed to
 * the caller, a TLS client during the handshake. The connection is already closed.
 */
class ServerCertificateRejectedException(
    val rejection: ServerCertificateRejection,
) : SSLSocketException(rejection.description) {
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsBadCertificate
}

/** Why [ServerCertificateRejectedException] was thrown. */
sealed interface ServerCertificateRejection {
    val description: String

    /** The server presented no certificate on a connection that was not resumed. */
    data object NoPeerCertificate : ServerCertificateRejection {
        override val description get() = "The server presented no certificate"
    }

    /** One certificate was larger than the [maxBytes] this client reads. */
    data class CertificateTooLarge(
        val sizeBytes: Int,
        val maxBytes: Int,
    ) : ServerCertificateRejection {
        override val description get() = "A server certificate ($sizeBytes bytes) exceeds the $maxBytes-byte limit"
    }

    /** The chain was longer than the [maxCertificates] this client reads. */
    data class ChainTooLong(
        val maxCertificates: Int,
    ) : ServerCertificateRejection {
        override val description get() = "The server's certificate chain is longer than $maxCertificates certificates"
    }

    /** The platform trust store refused the chain for [serverName]. */
    data class UntrustedBySystem(
        val serverName: String,
        val failure: SystemTrustFailure,
    ) : ServerCertificateRejection {
        override val description get() = "The system trust store does not trust the certificate for $serverName: ${failure.description}"
    }

    /** The connection's `ServerCertVerifier` rejected the chain. */
    data class RejectedByVerifier(
        val reason: String,
    ) : ServerCertificateRejection {
        override val description get() = "The server certificate verifier rejected the chain: $reason"
    }

    /**
     * The platform's chain verification refused the chain presented for [serverName]: [verdict] says why, [trustStore]
     * which roots it trusted, [chain] what the server sent.
     */
    data class ChainNotVerified(
        val serverName: String,
        val verdict: ChainVerdict,
        val trustStore: TrustStoreUsed,
        val chain: PresentedChain,
    ) : ServerCertificateRejection {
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
    data class X509(
        val code: Int,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "X509 verify error $code: $text"
    }

    /** Apple: Security.framework's status [code] (an `errSSL*` `OSStatus`) and its [text]. */
    data class SecTrust(
        val code: Int,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "OSStatus $code: $text"
    }

    /** The JVM's and Android's JSSE: the [reason] the certification path was refused (`CertPathValidatorException.Reason`, or the failing exception's name) and its [text]. */
    data class CertPath(
        val reason: String,
        val text: String,
    ) : PlatformVerifyError {
        override val description get() = "certification path $reason: $text"
    }
}

/** Which roots a refused chain was checked against. */
sealed interface TrustStoreUsed {
    val description: String

    /** A CA [file], loaded at once ([roots] certificates), and the hashed [directory] beside it, read on demand. */
    data class CaFile(
        val file: String,
        val directory: String,
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "$file ($roots roots) and $directory"
    }

    /** A Java key store [file] (`javax.net.ssl.trustStore`, or the JDK's `cacerts`), read at once: [roots] trusted certificates. */
    data class KeyStoreFile(
        val file: String,
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "$file ($roots roots)"
    }

    /** A Java key store [file] that could not be read, so its roots were not counted. */
    data class UnreadableKeyStoreFile(
        val file: String,
    ) : TrustStoreUsed {
        override val description get() = "$file (unreadable)"
    }

    /** The TLS library's compiled-in default paths, holding [roots] certificates once loaded. */
    data class DefaultPaths(
        val roots: Int,
    ) : TrustStoreUsed {
        override val description get() = "the TLS library's default paths ($roots roots)"
    }

    /** The operating system's own trust settings (Apple's keychain anchors). */
    data object SystemAnchors : TrustStoreUsed {
        override val description get() = "the system's trust settings"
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
    data class Certificates(
        val certificates: List<PresentedCertificate>,
    ) : PresentedChain {
        override val description get() = certificates.joinToString(prefix = "[", postfix = "]") { it.description }
    }

    /** The platform did not keep the chain. */
    data object NotReported : PresentedChain {
        override val description get() = "a chain the platform did not report"
    }
}

/** One presented certificate's [subject] and [issuer], as one-line names. Names only: no key material. */
class PresentedCertificate(
    val subject: String,
    val issuer: String,
) {
    val description: String get() = "$subject issued by $issuer"

    override fun equals(other: Any?): Boolean = other is PresentedCertificate && other.subject == subject && other.issuer == issuer

    override fun hashCode(): Int = 31 * subject.hashCode() + issuer.hashCode()

    override fun toString(): String = description
}

/** How a platform trust store (Security.framework's `SecTrust`) refused a chain. */
sealed interface SystemTrustFailure {
    val description: String

    /** Certificate [index] could not be copied into platform memory. */
    data class CopyFailed(
        val index: Int,
    ) : SystemTrustFailure {
        override val description get() = "certificate $index could not be copied"
    }

    /** The platform could not take certificate [index] as a DER X.509 certificate. */
    data class UnreadableCertificate(
        val index: Int,
    ) : SystemTrustFailure {
        override val description get() = "certificate $index is not a DER X.509 certificate"
    }

    /** The trust object could not be created; [osStatus] is the platform's status code. */
    data class TrustCreationFailed(
        val osStatus: Int,
    ) : SystemTrustFailure {
        override val description get() = "trust evaluation could not start (OSStatus $osStatus)"
    }

    /** Evaluation refused the chain with platform error [code] (a `CFError` code); [platformDescription] is its text. */
    data class Refused(
        val code: Long,
        val platformDescription: String,
    ) : SystemTrustFailure {
        override val description get() = "$platformDescription (CFError $code)"
    }

    /** Evaluation refused the chain without reporting an error. */
    data object RefusedWithoutError : SystemTrustFailure {
        override val description get() = "evaluation refused the chain"
    }
}

/**
 * Why [CertificateHashPinningException] rejected the peer. Sealed so each case carries case-specific data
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
    data class HashMismatch(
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
    data class CertificateTooLarge(
        val sizeBytes: Int,
        val maxBytes: Int,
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
    data class ValidityPeriodTooLong(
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
    data class NotTemporallyValid(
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
    data class UnsupportedPublicKey(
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
    data class CertificateParseFailed(
        val detail: String,
    ) : CertificateHashPinningFailure {
        override val description get() = "Pinned leaf certificate matched a pin but could not be parsed to check W3C constraints: $detail"
    }
}
