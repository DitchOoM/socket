package com.ditchoom.tcp

import com.ditchoom.outcome.Value
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.InternalSocketApi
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
 * On the JVM and Android a peer may send at most 32 TLS records in a row that carry no data (a KeyUpdate, a session ticket, an empty record): one
 * more ends the connection with a [com.ditchoom.transport.TransportFailure.Tls].
 *
 * **Warning:** Never use [Insecure] in production environments.
 */
@Value
class TlsConfig private constructor(
    /** How the server's certificate is checked. */
    val certificateCheck: CertificateCheck,
    /**
     * The protocols the client offers, most preferred first. Empty offers none: the handshake carries
     * no ALPN extension and a connection's [TcpConnection.tls] reports [ProtocolNegotiation.NotOffered].
     */
    val applicationProtocols: List<ApplicationProtocol>,
    /**
     * The certificate this client presents to a server that asks for one (mutual TLS, a server's [ClientAuth]); none unless
     * [withClientIdentity] set one.
     */
    internal val clientIdentity: ClientIdentityUse = ClientIdentityUse.None,
) : ClientTls {
    /** This config checking the server's certificate as [check] says. */
    fun withCertificateCheck(check: CertificateCheck): TlsConfig = TlsConfig(check, applicationProtocols, clientIdentity)

    /**
     * This config presenting [identity] to a server that asks for a certificate (mutual TLS), once the server passed [certificateCheck].
     * A connect whose identity cannot be used answers [TransportFailure.Tls.IdentityUnusable][com.ditchoom.transport.TransportFailure.Tls.IdentityUnusable] with the [TlsIdentityFault].
     *
     * On Node a client certificate is offered only over TLS 1.3: a connect with one to a server without TLS 1.3 fails, and nothing is presented.
     * **On Node the certificate can go out too early:** Node finishes the handshake before a [ServerCertVerifier][com.ditchoom.transport.tls.ServerCertVerifier]
     * that suspends has answered, so a server that such a verifier then refuses has seen the certificate and the name in it (never the private key
     * or any data). The chain, the name, pins, hashes and a verifier that answers without suspending are all asked before.
     */
    fun withClientIdentity(identity: TlsIdentity): TlsConfig =
        TlsConfig(certificateCheck, applicationProtocols, ClientIdentityUse.Presents(identity))

    /** This config offering [protocols], most preferred first: `withApplicationProtocols(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1"))`. */
    fun withApplicationProtocols(vararg protocols: ApplicationProtocol): TlsConfig = withApplicationProtocols(protocols.asList())

    /**
     * This config offering [protocols], most preferred first. Throws [InvalidApplicationProtocolException]
     * with [InvalidApplicationProtocol.OfferTooLong] when their encoded list cannot fit a ClientHello.
     */
    fun withApplicationProtocols(protocols: List<ApplicationProtocol>): TlsConfig =
        TlsConfig(certificateCheck, ApplicationProtocol.checkedOffer(protocols.toList()), clientIdentity)

    override fun toString(): String =
        "TlsConfig(certificateCheck=$certificateCheck, applicationProtocols=$applicationProtocols, clientIdentity=$clientIdentity)"

    companion object {
        /**
         * Chain and name checked; no application protocol offered. The roots are the platform's. On Linux native, that is
         * the file `SSL_CERT_FILE` names when it is readable (and `SSL_CERT_DIR` for the hashed directory), read once when
         * the process makes its first connection, otherwise the distribution's CA bundle.
         */
        val Default: TlsConfig = TlsConfig(CertificateCheck.Required.Default, emptyList())

        /** Nothing checked; no application protocol offered. For development/testing only. */
        @InsecureTlsApi
        val Insecure: TlsConfig = TlsConfig(CertificateCheck.Skipped, emptyList())
    }
}

/** Whether a [TlsConfig] presents a client certificate: sealed so that a platform that cannot present one must say so. Internal: an app sets it with [TlsConfig.withClientIdentity]. */
internal sealed interface ClientIdentityUse {
    data object None : ClientIdentityUse

    @Value
    class Presents(
        val identity: TlsIdentity,
    ) : ClientIdentityUse
}

/** What a [TlsConfig] asks of the check of the server and of the client's own proof, for a transport with a TLS of its own. Not what it offers. */
@InternalSocketApi
sealed interface TlsAsked {
    /** The chain and the name are checked, against the platform's trust. */
    data object ChainAndName : TlsAsked

    /** The chain is checked, and any name is taken. */
    data object ChainWithAnyName : TlsAsked

    /** Nothing is checked. */
    data object Nothing : TlsAsked

    /** Roots of the app's own, a pin or a verifier. */
    data object MoreOfTheServer : TlsAsked

    /** The client shows a certificate, whatever is checked besides. */
    data object ClientCertificate : TlsAsked
}

/** All that this config asks: a part it gets one day is named here too, or another transport would do less than it says (a test counts them). */
@InternalSocketApi
@InsecureTlsApi
fun TlsConfig.asked(): TlsAsked =
    when (clientIdentity) {
        is ClientIdentityUse.Presents -> TlsAsked.ClientCertificate
        ClientIdentityUse.None ->
            when (val check = certificateCheck) {
                CertificateCheck.Skipped -> TlsAsked.Nothing
                CertificateCheck.Required.Default -> TlsAsked.ChainAndName
                CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped) -> TlsAsked.ChainWithAnyName
                is CertificateCheck.Required, is CertificateCheck.PinnedKey, is CertificateCheck.ShortLivedCertificate,
                is CertificateCheck.VerifiersOnly,
                -> TlsAsked.MoreOfTheServer
            }
    }
