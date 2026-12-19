package com.ditchoom.transport

import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TlsIdentity

/**
 * The exhaustive, transport- and platform-neutral *cause* of a connection-establishment or I/O
 * failure — the structured discriminator; the free-form `platformError: String` is diagnostic detail
 * only.
 *
 * The same underlying condition (connection refused, untrusted certificate, out of memory during the
 * handshake, …) surfaces as a **different native string per platform** — JSSE messages on JVM, POSIX
 * errno text on Linux K/N, Network.framework / `Sec` codes on Apple, JS error `code`s on Node. Making
 * that string the thing callers switch on makes exhaustive, portable error handling impossible.
 *
 * Every platform mapper produces one of these instead. It mirrors the [com.ditchoom.quic.QuicError]
 * gold standard: a sealed hierarchy that a `when` discriminates exhaustively, with the raw platform
 * string demoted to non-discriminating diagnostic detail (the exception `message`/`cause`), never the
 * value callers branch on.
 *
 * Attached to the establishment exceptions via the [ConnectionFailure] interface — implemented by
 * [SocketConnectionException], [SocketUnknownHostException], [SocketTimeoutException] and
 * [SSLSocketException] — so `catch (e: SocketException) { (e as? ConnectionFailure)?.reason?.let { … } }`
 * is exhaustive and identical on every platform.
 *
 * Scope: this models *connect/handshake* failures. Post-establishment connection-loss is already an
 * exhaustive typed surface — the [SocketClosedException] subtypes (`ConnectionReset`, `BrokenPipe`,
 * `EndOfStream`, `General`) — so those conditions are deliberately **not** duplicated here.
 */
sealed interface ConnectionFailureReason {
    /** Human-readable one-line summary — for log/exception messages. The sealed value is the API. */
    val description: String

    /** The remote peer actively refused the connection (ECONNREFUSED / equivalent). */
    data object Refused : ConnectionFailureReason {
        override val description get() = "Connection refused by peer"
    }

    /** No route to the destination host (EHOSTUNREACH / equivalent). */
    data object HostUnreachable : ConnectionFailureReason {
        override val description get() = "No route to host"
    }

    /** No route to the destination network (ENETUNREACH / equivalent). */
    data object NetworkUnreachable : ConnectionFailureReason {
        override val description get() = "Network is unreachable"
    }

    /**
     * The user's settings withhold [access] from this app, so there is no path until they change it —
     * Apple's Local Network privacy grant, or cellular or Wi-Fi data turned off for the app. Retrying
     * cannot help; tell the user which switch to turn.
     */
    data class AccessDenied(
        val access: NetworkAccess,
    ) : ConnectionFailureReason {
        override val description get() = access.description
    }

    /** DNS resolution failed for the hostname (EAI_NONAME / UnknownHostException / equivalent). */
    data object UnknownHost : ConnectionFailureReason {
        override val description get() = "Hostname could not be resolved"
    }

    /** The connect / read / write deadline elapsed (ETIMEDOUT / SocketTimeout / equivalent). */
    data object Timeout : ConnectionFailureReason {
        override val description get() = "Operation timed out"
    }

    /** The peer's certificate failed validation — untrusted, expired, name-mismatch, etc. */
    data object TlsBadCertificate : ConnectionFailureReason {
        override val description get() = "Peer certificate validation failed"
    }

    /** A TLS handshake failure that is not specifically a certificate rejection. */
    data object TlsHandshake : ConnectionFailureReason {
        override val description get() = "TLS handshake failed"
    }

    /** Attempted TLS against a plaintext peer (or vice versa) — protocol/record mismatch. */
    data object TlsProtocolMismatch : ConnectionFailureReason {
        override val description get() = "TLS protocol mismatch (plaintext peer or record error)"
    }

    /** The server accepts none of the application protocols the client offered (RFC 7301 §3.2). */
    data object TlsNoApplicationProtocol : ConnectionFailureReason {
        override val description get() = "Server accepts none of the offered application protocols"
    }

    /** A TLS endpoint could not use the identity it was configured with, as [fault] says: a server was not bound, a client did not connect. */
    data class TlsIdentityUnusable(
        val fault: TlsIdentityFault,
    ) : ConnectionFailureReason {
        override val description get() = "TLS identity unusable: ${fault.description}"
    }

    /** The platform could not allocate memory to establish the connection (ENOMEM / equivalent). */
    data object OutOfMemory : ConnectionFailureReason {
        override val description get() = "Out of memory establishing connection"
    }

    /** No file descriptor was left for the socket, as [exhaustion] says (`EMFILE` / `ENFILE`). */
    data class DescriptorsExhausted(
        val exhaustion: DescriptorExhaustion,
    ) : ConnectionFailureReason {
        override val description get() = "Socket could not be created: ${exhaustion.description}"

        override fun toString(): String = "DescriptorsExhausted($exhaustion)"
    }

    /**
     * A condition this library does not (yet) classify. Preserves the [raw] platform string as
     * **diagnostic detail only** — do not branch on it; it varies per platform and per version. If a
     * new condition needs portable handling, promote it to its own case above and map it in every
     * platform mapper.
     */
    data class Unknown(
        val raw: String,
    ) : ConnectionFailureReason {
        override val description get() = "Unclassified connection failure: $raw"
    }
}

/** A kind of network access a user can withhold from one app in the system's settings. */
enum class NetworkAccess(
    val description: String,
) {
    /**
     * Reaching devices on the local network: Apple's Local Network privacy grant, or Android's
     * `ACCESS_LOCAL_NETWORK` runtime permission (Android 17+, for apps targeting API 37+).
     */
    LocalNetwork("This app is not allowed to reach the local network"),

    /** Cellular data for this app. */
    CellularData("Cellular data is turned off for this app"),

    /** Wi-Fi for this app. */
    WifiData("Wi-Fi is turned off for this app"),
}

/**
 * Implemented by the establishment/handshake exceptions that carry a structured
 * [ConnectionFailureReason]. Lets a caller recover the portable cause off the catch-all
 * [SocketException] without knowing the concrete subtype:
 *
 * ```kotlin
 * try {
 *     transport.connect(host, port, config)
 * } catch (e: SocketException) {
 *     when ((e as? ConnectionFailure)?.reason) {
 *         ConnectionFailureReason.Refused -> …
 *         ConnectionFailureReason.TlsBadCertificate -> …
 *         else -> …
 *     }
 * }
 * ```
 */
interface ConnectionFailure {
    val reason: ConnectionFailureReason
}

/** Why a [TlsIdentity] cannot be used. */
enum class TlsIdentityFault(
    val description: String,
) {
    /** The PEM or PKCS#12 bytes could not be read. */
    Unreadable("the certificate or key could not be read"),

    /** The identity holds no certificate or no private key. */
    Incomplete("no certificate or no private key"),

    /** The PKCS#12 store did not open with the password given. */
    WrongPassword("the PKCS#12 password is wrong"),

    /** The private key's algorithm is not one this platform supports. */
    UnsupportedKeyAlgorithm("the private key's algorithm is not supported here"),

    /** The private key does not belong to the leaf certificate. */
    KeyDoesNotMatch("the private key does not match the leaf certificate"),

    /** The platform cannot present a client certificate ([TlsConfig.withClientIdentity]) yet. */
    ClientIdentityUnsupported("this platform cannot present a client certificate yet"),

    /** The platform cannot serve TLS from a TCP server. */
    ServerTlsUnsupported("this platform cannot terminate TLS on a TCP server yet"),

    /** The platform cannot use a PEM identity; use [TlsIdentity.pkcs12] (Apple takes PKCS#12 only). */
    PemUnsupportedOnPlatform("this platform cannot use a PEM identity; use TlsIdentity.pkcs12"),

    /** The platform cannot serve [ClientAuth.Optional] (Apple: Network.framework has no way to ask without requiring). */
    ClientAuthOptionalUnsupported("this platform cannot serve ClientAuth.Optional; use None or Required"),
}
