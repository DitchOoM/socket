package com.ditchoom.tcp

import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InvalidApplicationProtocol
import com.ditchoom.transport.tls.InvalidApplicationProtocolException
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.TlsIdentity

/**
 * Configuration for TLS client connections: how the server's certificate is checked ([certificateCheck]), and which
 * [applicationProtocols] the client offers (RFC 7301 ALPN).
 *
 * By default the certificate chain and name are checked and nothing is offered. For development and testing,
 * use [Insecure] or [withCertificateCheck] to relax the check.
 *
 * **Warning:** Never use [Insecure] in production environments.
 */
data class TlsConfig private constructor(
    /** How the server's certificate is checked. */
    val certificateCheck: CertificateCheck,
    /**
     * The protocols the client offers, most preferred first. Empty offers none: the handshake carries
     * no ALPN extension and a connection's [TcpConnection.tls] reports [ProtocolNegotiation.NotOffered].
     */
    val applicationProtocols: List<ApplicationProtocol>,
    /**
     * The certificate this client presents to a server that asks for one (mutual TLS, a server's [ClientAuth]), or null to
     * present none. Presented only on the platforms that implement it (the JVM and Android); on any other the connect
     * answers [ConnectionFailureReason.TlsIdentityUnusable] with [TlsIdentityFault.ClientIdentityUnsupported].
     */
    val clientIdentity: TlsIdentity? = null,
) : ClientTls {
    /** This config checking the server's certificate as [check] says. */
    fun withCertificateCheck(check: CertificateCheck): TlsConfig = TlsConfig(check, applicationProtocols, clientIdentity)

    /**
     * This config presenting [identity] to a server that asks for a certificate (mutual TLS). A connect whose identity
     * cannot be used answers [ConnectionFailureReason.TlsIdentityUnusable] with the [TlsIdentityFault].
     */
    fun withClientIdentity(identity: TlsIdentity): TlsConfig = TlsConfig(certificateCheck, applicationProtocols, identity)

    /** This config offering [protocols], most preferred first: `withApplicationProtocols(Http2, Http1)`. */
    fun withApplicationProtocols(vararg protocols: ApplicationProtocol): TlsConfig = withApplicationProtocols(protocols.asList())

    /**
     * This config offering [protocols], most preferred first. Throws [InvalidApplicationProtocolException]
     * with [InvalidApplicationProtocol.OfferTooLong] when their encoded list cannot fit a ClientHello.
     */
    fun withApplicationProtocols(protocols: List<ApplicationProtocol>): TlsConfig =
        TlsConfig(certificateCheck, ApplicationProtocol.checkedOffer(protocols.toList()), clientIdentity)

    /** Returns `true` if the certificate or its name goes unchecked. */
    fun isInsecure(): Boolean =
        when (val check = certificateCheck) {
            CertificateCheck.Skipped -> true
            is CertificateCheck.Required -> check.hostname == HostnameCheck.Skipped
        }

    override fun equals(other: Any?): Boolean =
        other is TlsConfig &&
            certificateCheck == other.certificateCheck &&
            applicationProtocols == other.applicationProtocols &&
            clientIdentity == other.clientIdentity

    override fun hashCode(): Int = (31 * certificateCheck.hashCode() + applicationProtocols.hashCode()) * 31 + clientIdentity.hashCode()

    override fun toString(): String =
        "TlsConfig(certificateCheck=$certificateCheck, applicationProtocols=$applicationProtocols, clientIdentity=${clientIdentity ?: "none"})"

    companion object {
        /**
         * Chain and name checked; no application protocol offered. The roots are the platform's. On Linux native, that is
         * the file `SSL_CERT_FILE` names when it is readable (and `SSL_CERT_DIR` for the hashed directory), read once when
         * the process makes its first connection, otherwise the distribution's CA bundle.
         */
        val Default: TlsConfig = TlsConfig(CertificateCheck.Required(), emptyList(), null)

        /** Nothing checked; no application protocol offered. For development/testing only. */
        val Insecure: TlsConfig = TlsConfig(CertificateCheck.Skipped, emptyList(), null)
    }
}
