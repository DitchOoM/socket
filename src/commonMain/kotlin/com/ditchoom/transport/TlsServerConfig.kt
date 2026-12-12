package com.ditchoom.transport

import com.ditchoom.buffer.ReadBuffer

/**
 * How a TCP server speaks TLS: the [identity] it proves, the [applicationProtocols] it will pick from (RFC 7301),
 * whether and how it authenticates the client ([clientAuth]), and the oldest protocol it accepts
 * ([minimumVersion]). Set with [TransportConfig.withServerTls]; every connection the server accepts completes its
 * handshake before the server hands it over, and a connection whose handshake fails is closed and reported to the
 * observer as [HandshakeRefused], never ending the listener.
 *
 * ```
 * // Sensible defaults in one line:
 * ServerSocket.bind(8443, TransportConfig.Default.withServerTls(TlsIdentity.pem(chainPem, keyPem))) { serve { echo() } }
 *
 * // Overrides, each `with...` returning a copy:
 * val tls = TlsServerConfig.of(TlsIdentity.pem(chainPem, keyPem)).withApplicationProtocols(Http2, Http1)
 * ServerSocket.bind(8443, TransportConfig.Default.withServerTls(tls)) { serve { echo() } }
 * ```
 *
 * Defaults: TLS 1.2 and 1.3 with the platform's own safe suites, no client authentication, no ALPN.
 */
class TlsServerConfig private constructor(
    /** The certificate chain and private key this server presents. */
    val identity: TlsIdentity,
    /** The protocols this server picks from, most preferred first; the first the client offered wins. Empty picks none. */
    val applicationProtocols: List<ApplicationProtocol>,
    /** Whether the server asks the client for a certificate. */
    val clientAuth: ClientAuth,
    /** The oldest TLS version the server negotiates. */
    val minimumVersion: MinimumTlsVersion,
) {
    /** This config picking from [first], then [second] and [third] when given, most preferred first (a value class cannot be a vararg). */
    fun withApplicationProtocols(
        first: ApplicationProtocol,
        second: ApplicationProtocol? = null,
        third: ApplicationProtocol? = null,
    ): TlsServerConfig = withApplicationProtocols(listOfNotNull(first, second, third))

    /** This config picking from [protocols], most preferred first. Throws [InvalidApplicationProtocolException] when the list cannot be encoded. */
    fun withApplicationProtocols(protocols: List<ApplicationProtocol>): TlsServerConfig =
        TlsServerConfig(identity, ApplicationProtocol.checkedOffer(protocols.toList()), clientAuth, minimumVersion)

    /** This config authenticating the client as [auth] says. */
    fun withClientAuth(auth: ClientAuth): TlsServerConfig = TlsServerConfig(identity, applicationProtocols, auth, minimumVersion)

    /** This config refusing every version older than [version]. */
    fun withMinimumVersion(version: MinimumTlsVersion): TlsServerConfig =
        TlsServerConfig(identity, applicationProtocols, clientAuth, version)

    override fun equals(other: Any?): Boolean =
        other is TlsServerConfig &&
            identity == other.identity &&
            applicationProtocols == other.applicationProtocols &&
            clientAuth == other.clientAuth &&
            minimumVersion == other.minimumVersion

    override fun hashCode(): Int =
        ((identity.hashCode() * 31 + applicationProtocols.hashCode()) * 31 + clientAuth.hashCode()) * 31 + minimumVersion.hashCode()

    override fun toString(): String =
        "TlsServerConfig(identity=$identity, applicationProtocols=$applicationProtocols, clientAuth=$clientAuth, minimumVersion=$minimumVersion)"

    companion object {
        /** A server presenting [identity]: TLS 1.2+, no client authentication, no ALPN. */
        fun of(identity: TlsIdentity): TlsServerConfig = TlsServerConfig(identity, emptyList(), ClientAuth.None, MinimumTlsVersion.Tls12)
    }
}

/** The oldest TLS version a server accepts: 1.2 or 1.3, nothing older can be asked for. */
enum class MinimumTlsVersion {
    Tls12,
    Tls13,
}

/**
 * A certificate chain and its private key: what a TLS server proves to its clients ([TlsServerConfig.of]), and what a TLS
 * client proves to a server that asks for a certificate ([TlsConfig.withClientIdentity], mutual TLS). The library reads the
 * buffers once, when the server binds or the client connects, and keeps no reference to them: the caller may clear them
 * once that answers.
 */
sealed interface TlsIdentity {
    companion object {
        /** The PEM identity of [chain] (certificates, leaf first) and [privateKey] (one unencrypted PKCS#8 key); see [Pem]. */
        fun pem(
            chain: ReadBuffer,
            privateKey: ReadBuffer,
        ): TlsIdentity = Pem(chain, privateKey)

        /** The identity in the PKCS#12 [store], opened with [password]; see [Pkcs12]. */
        fun pkcs12(
            store: ReadBuffer,
            password: CharArray,
        ): TlsIdentity = Pkcs12(store, password)
    }

    /**
     * PEM text: [chain] holds the certificates leaf first (`BEGIN CERTIFICATE`), [privateKey] one unencrypted PKCS#8 key
     * (`BEGIN PRIVATE KEY`) for the leaf. Each is read from its position to its limit; neither position moves.
     */
    data class Pem(
        val chain: ReadBuffer,
        val privateKey: ReadBuffer,
    ) : TlsIdentity {
        override fun toString(): String = "Pem(chain=${chain.remaining()} bytes, privateKey=redacted)"
    }

    /**
     * A PKCS#12 store ([store], read from its position to its limit) holding the key and chain, opened with [password].
     * The only form every platform can open without touching a host keychain.
     */
    data class Pkcs12(
        val store: ReadBuffer,
        val password: CharArray,
    ) : TlsIdentity {
        override fun equals(other: Any?): Boolean = other is Pkcs12 && store == other.store && password.contentEquals(other.password)

        override fun hashCode(): Int = 31 * store.hashCode() + password.contentHashCode()

        override fun toString(): String = "Pkcs12(store=${store.remaining()} bytes, password=redacted)"
    }
}

/** Whether a TLS server asks its clients for a certificate. */
sealed interface ClientAuth {
    /** No certificate is requested. */
    data object None : ClientAuth

    /** A certificate is requested; a client that sends none is served, a client whose chain [trust] refuses is not. */
    data class Optional(
        val trust: ClientTrust,
    ) : ClientAuth

    /** A certificate is required: a client that sends none, or whose chain [trust] refuses, is refused. */
    data class Required(
        val trust: ClientTrust,
    ) : ClientAuth
}

/** The roots a server trusts for the certificates its clients present. */
sealed interface ClientTrust {
    /** The platform's own trust store. */
    data object System : ClientTrust

    /** Only the PEM certificates in [pem] (`BEGIN CERTIFICATE`, any number), read from its position to its limit. */
    data class Anchors(
        val pem: ReadBuffer,
    ) : ClientTrust {
        override fun toString(): String = "Anchors(${pem.remaining()} bytes)"
    }
}

/** What a connection's peer presented as its certificate. */
sealed interface PeerCertificates {
    /** The platform does not say. */
    data object NotReported : PeerCertificates

    /** The peer sent no certificate. */
    data object Anonymous : PeerCertificates

    /** The peer's chain as DER, leaf first, each a read-only buffer the caller owns. */
    data class Presented(
        val chain: List<ReadBuffer>,
    ) : PeerCertificates {
        override fun toString(): String = "Presented(${chain.size} certificates)"
    }
}
