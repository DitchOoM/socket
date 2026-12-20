package com.ditchoom.tcp

import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.InvalidApplicationProtocolException
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.TlsIdentity

/**
 * How a TCP server speaks TLS: the [identity] it proves, the [applicationProtocols] it will pick from (RFC 7301),
 * whether and how it authenticates the client ([clientAuth]), and the oldest protocol it accepts
 * ([minimumVersion]). Passed as `tls` to `bindTcp`; every connection the server accepts completes its
 * handshake before the server hands it over, and a connection whose handshake fails is closed and reported to the
 * observer as [HandshakeRefused], never ending the listener.
 *
 * ```
 * // Sensible defaults in one line:
 * bindTcp(BindTo.anyAddress(Port(8443)), tls = TlsServerConfig.of(TlsIdentity.pem(chainPem, keyPem))) { serve { echo() } }
 *
 * // Overrides, each `with...` returning a copy:
 * val tls = TlsServerConfig.of(TlsIdentity.pem(chainPem, keyPem)).withApplicationProtocols(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1"))
 * bindTcp(BindTo.anyAddress(Port(8443)), tls = tls) { serve { echo() } }
 * ```
 *
 * Defaults: TLS 1.2 and 1.3 with the platform's own safe suites, no client authentication, no ALPN.
 */
data class TlsServerConfig private constructor(
    /** The certificate chain and private key this server presents. */
    val identity: TlsIdentity,
    /** The protocols this server picks from, most preferred first; the first the client offered wins. Empty picks none. */
    val applicationProtocols: List<ApplicationProtocol>,
    /** Whether the server asks the client for a certificate. */
    val clientAuth: ClientAuth,
    /** The oldest TLS version the server negotiates. */
    val minimumVersion: MinimumTlsVersion,
) : ServerTls {
    /** This config picking from [protocols], most preferred first: `withApplicationProtocols(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1"))`. */
    fun withApplicationProtocols(vararg protocols: ApplicationProtocol): TlsServerConfig = withApplicationProtocols(protocols.asList())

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
