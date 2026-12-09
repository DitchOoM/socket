package com.ditchoom.socket

/**
 * Configuration for TLS client connections: how the server's certificate is checked, and which
 * [applicationProtocols] the client offers (RFC 7301 ALPN).
 *
 * By default, all security validations are enabled and nothing is offered. For development and
 * testing, use [Insecure] to disable certificate validation.
 *
 * **Warning:** Never use [Insecure] in production environments.
 */
class TlsConfig private constructor(
    /** Verify server certificate against trusted CAs. */
    val verifyCertificates: Boolean,
    /** Verify that the certificate hostname matches the connection hostname. */
    val verifyHostname: Boolean,
    /** Allow connections to servers with expired certificates. */
    val allowExpiredCertificates: Boolean,
    /** Allow connections to servers with self-signed certificates. */
    val allowSelfSigned: Boolean,
    /**
     * The protocols the client offers, most preferred first. Empty offers none: the handshake carries
     * no ALPN extension and a connection's [ClientSocket.tls] reports [ProtocolNegotiation.NotOffered].
     */
    val applicationProtocols: List<ApplicationProtocol>,
) {
    @Deprecated(
        "Start from TlsConfig.Default or TlsConfig.Insecure and use with…; a sealed trust policy replaces these flags",
        ReplaceWith("TlsConfig.Default"),
    )
    constructor(
        verifyCertificates: Boolean = true,
        verifyHostname: Boolean = true,
        allowExpiredCertificates: Boolean = false,
        allowSelfSigned: Boolean = false,
    ) : this(verifyCertificates, verifyHostname, allowExpiredCertificates, allowSelfSigned, emptyList())

    /**
     * This config offering [protocols], most preferred first. Throws [InvalidApplicationProtocolException]
     * with [InvalidApplicationProtocol.OfferTooLong] when their encoded list cannot fit a ClientHello.
     */
    fun withApplicationProtocols(protocols: List<ApplicationProtocol>): TlsConfig =
        TlsConfig(
            verifyCertificates,
            verifyHostname,
            allowExpiredCertificates,
            allowSelfSigned,
            ApplicationProtocol.checkedOffer(protocols.toList()),
        )

    /** Returns `true` if any security validation is disabled. */
    fun isInsecure(): Boolean = !verifyCertificates || !verifyHostname || allowExpiredCertificates || allowSelfSigned

    override fun equals(other: Any?): Boolean =
        other is TlsConfig &&
            verifyCertificates == other.verifyCertificates &&
            verifyHostname == other.verifyHostname &&
            allowExpiredCertificates == other.allowExpiredCertificates &&
            allowSelfSigned == other.allowSelfSigned &&
            applicationProtocols == other.applicationProtocols

    override fun hashCode(): Int {
        var h = verifyCertificates.hashCode()
        h = 31 * h + verifyHostname.hashCode()
        h = 31 * h + allowExpiredCertificates.hashCode()
        h = 31 * h + allowSelfSigned.hashCode()
        return 31 * h + applicationProtocols.hashCode()
    }

    override fun toString(): String =
        "TlsConfig(verifyCertificates=$verifyCertificates, verifyHostname=$verifyHostname, " +
            "allowExpiredCertificates=$allowExpiredCertificates, allowSelfSigned=$allowSelfSigned, " +
            "applicationProtocols=$applicationProtocols)"

    companion object {
        /** All security validation enabled; no application protocol offered. */
        val Default: TlsConfig =
            TlsConfig(
                verifyCertificates = true,
                verifyHostname = true,
                allowExpiredCertificates = false,
                allowSelfSigned = false,
                applicationProtocols = emptyList(),
            )

        /** All validation disabled; no application protocol offered. For development/testing only. */
        val Insecure: TlsConfig =
            TlsConfig(
                verifyCertificates = false,
                verifyHostname = false,
                allowExpiredCertificates = true,
                allowSelfSigned = true,
                applicationProtocols = emptyList(),
            )

        @Deprecated("Renamed", ReplaceWith("TlsConfig.Default"))
        val DEFAULT: TlsConfig get() = Default

        @Deprecated("Renamed", ReplaceWith("TlsConfig.Insecure"))
        val INSECURE: TlsConfig get() = Insecure
    }
}
