@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.LocalStall
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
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
 * │   ├── EndOfStreamException           — clean EOF (bytesRead ≤ 0)
 * │   └── EndUnconfirmed                   — TCP ended without TLS's close_notify
 * ├── SocketConnectionException          — failed to establish connection   (ConnectionFailure)
 * │   ├── Refused                        — ECONNREFUSED
 * │   ├── NetworkUnreachable             — ENETUNREACH
 * │   ├── HostUnreachable                — EHOSTUNREACH
 * │   └── Other(reason)                  — any other typed reason (e.g. OutOfMemory)
 * ├── SocketUnknownHostException         — DNS resolution failed            (ConnectionFailure)
 * ├── SocketTimeoutException             — connect / read / write timeout   (ConnectionFailure)
 * ├── SocketIOException                  — generic I/O error (catch-all)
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
    override val cause: Throwable? = null,
) : PlatformIOException(cause),
    Described {
    /** Derived from the typed fault each subclass holds, on demand: nothing is built on the throw path. */
    abstract override val message: String

    final override fun describe(out: FactWriter) = describeTo(out)
}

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
    override val cause: Throwable? = null,
) : SocketException(cause) {
    /** Generic close: the [fault] says why. */
    class General(
        val fault: ClosedFault = ClosedFault.Closed,
        cause: Throwable? = null,
    ) : SocketClosedException(cause) {
        override val message: String get() = fault.describe()
    }

    /** Peer sent RST (ECONNRESET / ECONNABORTED). [platform] is the platform's own words, diagnostic only. */
    class ConnectionReset(
        val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketClosedException(cause) {
        override val message: String get() = "Connection reset by peer" + platform.suffix()
    }

    /** Wrote to a peer that already closed its end (EPIPE). [platform] is the platform's own words, diagnostic only. */
    class BrokenPipe(
        val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketClosedException(cause) {
        override val message: String get() = "Broken pipe" + platform.suffix()
    }

    /** Clean EOF — peer closed the connection gracefully (bytesRead ≤ 0). */
    class EndOfStream(
        cause: Throwable? = null,
    ) : SocketClosedException(cause) {
        override val message: String get() = "Connection closed by peer"
    }

    /**
     * The connection ended without the peer's TLS `close_notify`, so what it sent may be whole or cut short
     * (RFC 8446 §6.1): a peer that skips it, a broken one, or someone on the path. Every byte that arrived is read first; then every read fails with this
     * (`End.Lost` with `LossKind.EndUnconfirmed` from the scoped reads and sessions).
     *
     * JVM, Android and Linux tell. Apple's Network.framework and Node do not: there it reads as a clean end, so over TLS
     * too, data that only a close ends cannot be known whole.
     */
    class EndUnconfirmed
        @InternalSocketApi
        constructor() : SocketClosedException() {
            override val message: String get() = "The connection ended without TLS close_notify"
        }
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
    override val cause: Throwable? = null,
) : SocketException(cause),
    ConnectionFailure {
    /** Where the connect was going when it failed. */
    abstract val dialed: Dialed

    /**
     * What the platform said beyond [reason]: its own text, or nothing. **Non-discriminating diagnostic detail** only, which varies
     * per platform and version. Branch on [reason], never on it.
     */
    abstract val platform: PlatformDetail

    override val message: String get() = "${reason.description}: $dialed${platform.suffix()}"

    /** The remote host actively refused the connection (ECONNREFUSED). */
    class Refused(
        override val dialed: Dialed,
        override val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketConnectionException(cause) {
        override val reason: ConnectionFailureReason get() = ConnectionFailureReason.Refused
    }

    /** No route to the destination network (ENETUNREACH). */
    class NetworkUnreachable(
        override val dialed: Dialed,
        override val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketConnectionException(cause) {
        override val reason: ConnectionFailureReason get() = ConnectionFailureReason.NetworkUnreachable
    }

    /** No route to the destination host (EHOSTUNREACH). */
    class HostUnreachable(
        override val dialed: Dialed,
        override val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketConnectionException(cause) {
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
        override val dialed: Dialed,
        override val platform: PlatformDetail = PlatformDetail.None,
        cause: Throwable? = null,
    ) : SocketConnectionException(cause)
}

/** What the platform said about a failure beyond its [ConnectionFailureReason]: its own text, or nothing. Diagnostic only; never branch on it. */
sealed interface PlatformDetail {
    /** The platform said nothing more. */
    data object None : PlatformDetail

    /** The platform's own words. */
    data class Text(
        val text: String,
    ) : PlatformDetail

    companion object {
        /** What a platform call's message says: its words, or nothing when it gave none. */
        fun of(message: String?): PlatformDetail = if (message == null) None else Text(message)
    }

    /** The platform's words, or [default] when it said nothing. */
    fun textOr(default: String): String = if (this is Text) text else default

    /** A message tail: ` (text)`, or nothing. */
    fun suffix(): String = if (this is Text) " ($text)" else ""
}

// ──────────────────────────────────────────────────────────────────────
// DNS
// ──────────────────────────────────────────────────────────────────────

/**
 * DNS resolution failed for [name], for [answer]. Only a name can fail to resolve: an IP literal is never resolved.
 */
class SocketUnknownHostException(
    val name: Host.Name,
    val answer: Unresolved,
    override val cause: Throwable? = null,
) : SocketException(cause),
    ConnectionFailure {
    override val message: String get() = "Failed to get a socket address for hostname: $name ($answer)"
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.UnknownHost
}

/** Why a name has no address: the resolver answered that it has none, or could not answer. */
sealed interface Unresolved {
    /** The resolver answered, and the name has no address. */
    data object NoAddress : Unresolved

    /** The resolver could not answer, for [why]. */
    data class Failed(
        val why: ResolveFailure,
    ) : Unresolved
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

    /** The connect handshake exceeded [deadline]; [dialed] is where it was going. */
    data class Connect(
        val deadline: Duration,
        val dialed: Dialed,
    ) : TimeoutContext {
        override fun describe(): String = "Connection to $dialed timed out after $deadline"
    }

    /** A read exceeded [deadline] (the `Deadline.Within` contract). */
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
        val detail: PlatformDetail,
    ) : TimeoutContext {
        override fun describe(): String = detail.textOr("Operation timed out")
    }
}

/**
 * A socket operation timed out (connect / read / write). The typed [context] is the source of truth;
 * [message] is derived from it lazily (see [TimeoutContext]). A connect's [TimeoutContext.Connect] says where it was going.
 */
class SocketTimeoutException(
    val context: TimeoutContext,
    /**
     * Whether this process stalled around the timeout, so it was not (only) the network's silence; see [LocalStall].
     */
    val localStall: LocalStall,
    override val cause: Throwable? = null,
) : SocketException(cause),
    ConnectionFailure {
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
    val fault: IoFault,
    override val cause: Throwable? = null,
) : SocketException(cause) {
    override val message: String get() = fault.describe()
}

/**
 * The platform ran out of a resource ([reason]: descriptors, memory) while a socket was used for something that names no connect target:
 * an accept, an open, a read. A connect that ran out of one is a [SocketConnectionException.Other], which names where it was going.
 */
class SocketResourceException(
    override val reason: ConnectionFailureReason,
    val platform: PlatformDetail = PlatformDetail.None,
    cause: Throwable? = null,
) : SocketException(cause),
    ConnectionFailure {
    override val message: String get() = reason.description + platform.suffix()
}

// ──────────────────────────────────────────────────────────────────────
// TLS / SSL
// ──────────────────────────────────────────────────────────────────────

/**
 * Base class for TLS/SSL errors.
 */
sealed class SSLSocketException(
    cause: Throwable? = null,
) : SocketException(cause),
    ConnectionFailure

/**
 * The TLS handshake failed (certificate validation, protocol mismatch, etc.).
 *
 * [reason] defaults to [ConnectionFailureReason.TlsHandshake]; a mapper that can tell the failure was
 * specifically a certificate rejection passes [ConnectionFailureReason.TlsBadCertificate].
 */
class SSLHandshakeFailedException(
    val fault: TlsFault,
    cause: Throwable? = null,
    override val reason: ConnectionFailureReason = ConnectionFailureReason.TlsHandshake,
) : SSLSocketException(cause) {
    constructor(source: Exception) : this(TlsFault.Platform(PlatformDetail.of(source.message)), source)

    override val message: String get() = fault.describe()
}

/**
 * A TLS/SSL protocol error that is not a handshake failure (e.g. TLS attempted against a plaintext peer).
 */
class SSLProtocolException(
    val fault: TlsFault,
    cause: Throwable? = null,
    override val reason: ConnectionFailureReason = ConnectionFailureReason.TlsProtocolMismatch,
) : SSLSocketException(cause) {
    override val message: String get() = fault.describe()
}

/**
 * The server answered the ALPN offer with a `no_application_protocol` alert (RFC 7301 §3.2): it speaks none of
 * [offered]. Retrying with the same offer fails the same way.
 */
class NoApplicationProtocolException(
    val offered: List<ApplicationProtocol>,
    cause: Throwable? = null,
) : SSLSocketException(cause) {
    override val message: String get() = "The server accepts none of the offered application protocols $offered"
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
) : SSLSocketException(cause) {
    override val message: String get() = failure.description
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsBadCertificate
}

/**
 * A client refused the server's certificate chain, for [rejection]: a QUIC client before the connection is handed to
 * the caller, a TLS client during the handshake. The connection is already closed.
 */
class ServerCertificateRejectedException(
    val rejection: PeerCertificateRejection,
) : SSLSocketException() {
    override val message: String get() = rejection.description
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsBadCertificate
}

/** A TLS endpoint could not use its configured identity ([fault]): thrown from a bind, which is then not bound, or from a connect. */
class TlsIdentityException(
    val fault: TlsIdentityFault,
    cause: Throwable? = null,
) : SSLSocketException(cause) {
    override val message: String get() = "TLS identity unusable: ${fault.description}"
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsIdentityUnusable(fault)
}

/**
 * A server refused the certificate chain a client presented, for [rejection] ([PeerCertificateRejection.NoPeerCertificate]
 * when [ClientAuth.Required] found none): the connection is closed and the server goes on accepting.
 */
class ClientCertificateRejectedException(
    val rejection: PeerCertificateRejection,
    cause: Throwable? = null,
) : SSLSocketException(cause) {
    override val message: String get() = rejection.description
    override val reason: ConnectionFailureReason get() = ConnectionFailureReason.TlsBadCertificate
}

/**
 * Why a peer's certificate chain was refused: a client refusing the server's ([ServerCertificateRejectedException]), or a
 * server refusing the client's ([ClientCertificateRejectedException]).
 */
sealed interface PeerCertificateRejection {
    val description: String

    /** The peer presented no certificate on a connection that was not resumed (a server that requires one found none). */
    data object NoPeerCertificate : PeerCertificateRejection {
        override val description get() = "The peer presented no certificate"
    }

    /** One certificate was larger than the [maxBytes] this client reads. */
    data class CertificateTooLarge(
        val sizeBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : PeerCertificateRejection {
        override val description get() = "A server certificate ($sizeBytes bytes) exceeds the $maxBytes-byte limit"
    }

    /** The chain was longer than the [maxCertificates] this client reads. */
    data class ChainTooLong(
        val maxCertificates: Int,
    ) : PeerCertificateRejection {
        override val description get() = "The server's certificate chain is longer than $maxCertificates certificates"
    }

    /** The platform trust store refused the chain for [serverName]. */
    data class UntrustedBySystem(
        val serverName: String,
        val failure: SystemTrustFailure,
    ) : PeerCertificateRejection {
        override val description get() = "The system trust store does not trust the certificate for $serverName: ${failure.description}"
    }

    /** The connection's `ServerCertVerifier` rejected the chain. */
    data class RejectedByVerifier(
        val reason: String,
    ) : PeerCertificateRejection {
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

    /** Only the certificates the application supplied (`ClientTrust.Anchors`); the host's own roots were not consulted. */
    data object SuppliedAnchors : TrustStoreUsed {
        override val description get() = "the anchors the application supplied"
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
