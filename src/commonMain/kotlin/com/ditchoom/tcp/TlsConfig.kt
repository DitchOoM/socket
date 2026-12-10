package com.ditchoom.tcp

import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.InvalidApplicationProtocol
import com.ditchoom.transport.InvalidApplicationProtocolException

/**
 * Configuration for TLS client connections: how the server's certificate is checked ([certificateCheck]), and which
 * [applicationProtocols] the client offers (RFC 7301 ALPN).
 *
 * By default the certificate chain and name are checked and nothing is offered. For development and testing,
 * use [Insecure] or [withCertificateCheck] to relax the check.
 *
 * **Warning:** Never use [Insecure] in production environments.
 */
class TlsConfig private constructor(
    /** How the server's certificate is checked. */
    val certificateCheck: CertificateCheck,
    /**
     * The protocols the client offers, most preferred first. Empty offers none: the handshake carries
     * no ALPN extension and a connection's [ClientSocket.tls] reports [ProtocolNegotiation.NotOffered].
     */
    val applicationProtocols: List<ApplicationProtocol>,
) {
    /** This config checking the server's certificate as [check] says. */
    fun withCertificateCheck(check: CertificateCheck): TlsConfig = TlsConfig(check, applicationProtocols)

    /**
     * This config offering [protocols], most preferred first. Throws [InvalidApplicationProtocolException]
     * with [InvalidApplicationProtocol.OfferTooLong] when their encoded list cannot fit a ClientHello.
     */
    fun withApplicationProtocols(protocols: List<ApplicationProtocol>): TlsConfig =
        TlsConfig(certificateCheck, ApplicationProtocol.checkedOffer(protocols.toList()))

    /** Returns `true` if the certificate or its name goes unchecked. */
    fun isInsecure(): Boolean =
        when (val check = certificateCheck) {
            CertificateCheck.Skipped -> true
            is CertificateCheck.Required -> check.hostname == HostnameCheck.Skipped
        }

    override fun equals(other: Any?): Boolean =
        other is TlsConfig && certificateCheck == other.certificateCheck && applicationProtocols == other.applicationProtocols

    override fun hashCode(): Int = 31 * certificateCheck.hashCode() + applicationProtocols.hashCode()

    override fun toString(): String = "TlsConfig(certificateCheck=$certificateCheck, applicationProtocols=$applicationProtocols)"

    companion object {
        /** Chain and name checked; no application protocol offered. */
        val Default: TlsConfig = TlsConfig(CertificateCheck.Required(), emptyList())

        /** Nothing checked; no application protocol offered. For development/testing only. */
        val Insecure: TlsConfig = TlsConfig(CertificateCheck.Skipped, emptyList())
    }
}
