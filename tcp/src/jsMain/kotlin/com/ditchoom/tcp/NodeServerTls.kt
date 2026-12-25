@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlin.time.Duration

/** What a Node `tls.Server` needs from a [TlsServerConfig], and what it reports about a connection that finished or failed its handshake. */
internal object NodeServerTls {
    /**
     * The options of `tls.createServer`: the identity (read once, here, by Node), the ALPN preference, the minimum version, and
     * the client-certificate policy. A required client certificate is checked by Node itself (`requestCert` and
     * `rejectUnauthorized`) against the anchors only; an optional one is requested and judged after the handshake
     * ([refusalAfterHandshake]), because a client without one must still be served. Throws
     * [com.ditchoom.transport.TlsIdentityException] for an identity Node cannot use.
     */
    fun options(
        config: TlsServerConfig,
        handshakeTimeout: Duration,
    ): dynamic {
        val options: dynamic = js("({})")
        val roots = trustRoots(config.clientAuth)
        // The identity is found unusable here, at bind, not at the first connection.
        // tls.Server builds its own context from these options (it takes no `secureContext`): checked once by a context made here.
        NodeIdentity.context(config.identity, roots)
        NodeIdentity.applyTo(config.identity, options)
        if (roots != null) options.ca = roots
        options.minVersion = if (config.minimumVersion == MinimumTlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
        options.allowHalfOpen = true
        // On the raw socket from its accept, so the handshake's own records leave at once too.
        options.noDelay = true
        if (config.applicationProtocols.isNotEmpty()) {
            options.ALPNProtocols = config.applicationProtocols.map { it.name }.toTypedArray()
        }
        when (config.clientAuth) {
            ClientAuth.None -> Unit
            is ClientAuth.Optional -> {
                options.requestCert = true
                options.rejectUnauthorized = false
            }
            is ClientAuth.Required -> {
                options.requestCert = true
                options.rejectUnauthorized = true
            }
        }
        if (handshakeTimeout.isFinite()) options.handshakeTimeout = handshakeTimeout.inWholeMilliseconds.toDouble()
        return options
    }

    /** The CAs a client's certificate is checked against: only the anchors the config names, or this process's roots for [ClientTrust.System]. */
    private fun trustRoots(auth: ClientAuth): Array<String>? =
        when (auth) {
            ClientAuth.None -> null
            is ClientAuth.Optional -> trustRoots(auth.trust)
            is ClientAuth.Required -> trustRoots(auth.trust)
        }

    private fun trustRoots(trust: ClientTrust): Array<String>? =
        when (trust) {
            ClientTrust.System -> systemCaCertificates
            is ClientTrust.Anchors -> arrayOf(pemText(trust.pem))
        }

    /** The PEM text in [pem], from its position to its limit; the position does not move. */
    private fun pemText(pem: ReadBuffer): String {
        val view = pem.asUint8Array(pem.position(), pem.remaining())
        return nodeModule("buffer").Buffer.from(view.buffer, view.byteOffset, view.byteLength).toString("latin1") as String
    }

    /**
     * The judgement of a connection whose handshake completed with `rejectUnauthorized` false (an [ClientAuth.Optional] server):
     * a certificate that was presented and not trusted refuses the connection; none presented is served. Null serves it.
     */
    fun refusalAfterHandshake(
        socket: dynamic,
        auth: ClientAuth,
    ): TransportException? {
        if (auth !is ClientAuth.Optional) return null
        if (!presented(socket)) return null
        if (socket.authorized == true) return null
        return rejection(socket.authorizationError, null, auth)
    }

    private fun presented(socket: dynamic): Boolean = socket.getPeerCertificate()?.raw != null

    /** A failed handshake, from Node's `tlsClientError`, as the typed exception the observer is told. */
    fun failure(
        error: dynamic,
        socket: dynamic,
        config: TlsServerConfig,
        handshakeTimeout: Duration,
    ): TransportException {
        val code = (error?.code as? String).orEmpty()
        val message = (error?.message as? String).orEmpty()
        val said = "$code $message".lowercase()
        return when {
            code == "ERR_TLS_HANDSHAKE_TIMEOUT" ->
                TransportException(TlsFault.HandshakeTimedOut(handshakeTimeout))
            "no_application_protocol" in said || "no application protocol" in said ->
                TransportException(TransportFailure.Tls.NoApplicationProtocol(config.applicationProtocols))
            // A client certificate Node refused (`rejectUnauthorized`) ends the connection with no error of its own: the reason is the socket's.
            socket?.authorizationError != null ->
                rejection(socket.authorizationError, null, config.clientAuth)
                    ?: TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(message)))
            else ->
                rejection(error, config, config.clientAuth)
                    ?: TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(message.ifEmpty { null })))
        }
    }

    /** A refusal of the client's certificate, or null when [error] is some other failure (null [config]: [error] is known to be one). */
    private fun rejection(
        error: dynamic,
        config: TlsServerConfig?,
        auth: ClientAuth,
    ): TransportException? {
        val verifyCode = error as? String
        val code = verifyCode ?: (error?.code as? String).orEmpty()
        val message = if (verifyCode != null) "client certificate $verifyCode" else (error?.message as? String).orEmpty()
        val said = "$code $message".lowercase()
        if ("peer_did_not_return_a_certificate" in said || "peer did not return a certificate" in said) {
            return TransportException(
                TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            )
        }
        val fault = faultOf(code.uppercase()) ?: if (config == null) ChainFault.Other else return null
        val rejection =
            PeerCertificateRejection.ChainNotVerified(
                "the client",
                ChainVerdict(fault, PlatformVerifyError.X509(0, message.ifEmpty { code })),
                trustUsed(auth),
                PresentedChain.NotReported,
            )
        return TransportException(TransportFailure.Tls.ClientCertificateRejected(rejection))
    }

    /** The roots a client's certificate was checked against, as far as Node says: only the anchors the application supplied are named. */
    private fun trustUsed(auth: ClientAuth): TrustStoreUsed {
        val trust =
            when (auth) {
                ClientAuth.None -> null
                is ClientAuth.Optional -> auth.trust
                is ClientAuth.Required -> auth.trust
            }
        return if (trust is ClientTrust.Anchors) TrustStoreUsed.SuppliedAnchors else TrustStoreUsed.NotReported
    }

    /** Node's X509 verification codes (the `X509_V_ERR_*` names) as the portable fault, or null for a code that is not one. */
    private fun faultOf(code: String): ChainFault? =
        when (code) {
            "CERT_HAS_EXPIRED", "CRL_HAS_EXPIRED" -> ChainFault.Expired
            "CERT_NOT_YET_VALID", "CRL_NOT_YET_VALID" -> ChainFault.NotYetValid
            "UNABLE_TO_VERIFY_LEAF_SIGNATURE", "DEPTH_ZERO_SELF_SIGNED_CERT", "SELF_SIGNED_CERT_IN_CHAIN",
            "UNABLE_TO_GET_ISSUER_CERT", "UNABLE_TO_GET_ISSUER_CERT_LOCALLY", "CERT_UNTRUSTED",
            -> ChainFault.UntrustedIssuer
            "CERT_SIGNATURE_FAILURE", "CERT_REVOKED", "INVALID_CA", "PATH_LENGTH_EXCEEDED", "INVALID_PURPOSE",
            "CERT_REJECTED",
            -> ChainFault.Other
            else -> null
        }

    /** What the handshake of [socket] settled, with the client's chain when it was asked for one. */
    fun negotiated(
        socket: dynamic,
        config: TlsServerConfig,
    ): Tls.Negotiated {
        val picked = socket.alpnProtocol as? String
        val alpn =
            when {
                config.applicationProtocols.isEmpty() -> ProtocolNegotiation.NotOffered
                picked.isNullOrEmpty() -> ProtocolNegotiation.NotNegotiated
                else ->
                    config.applicationProtocols.firstOrNull { it.octetString() == picked }?.let { ProtocolNegotiation.Agreed(it) }
                        ?: throw TransportException(TlsFault.ApplicationProtocolUnrecognised)
            }
        val version =
            when (val protocol = socket.getProtocol() as? String) {
                "TLSv1.2" -> TlsVersion.Tls12
                "TLSv1.3" -> TlsVersion.Tls13
                else -> throw TransportException(TlsFault.NotATlsVersion(protocol.toString()))
            }
        val resumption =
            when {
                socket.isSessionReused() != true -> TlsResumption.Full
                version == TlsVersion.Tls13 -> TlsResumption.Ticket
                else -> TlsResumption.Resumed
            }
        return Tls.Negotiated(alpn, version, resumption, peerCertificates(socket, config.clientAuth))
    }

    /** The chain the client sent, leaf first, as Node's own DER buffers (views, not copies); anonymous when none, unreported when none was asked for. */
    private fun peerCertificates(
        socket: dynamic,
        auth: ClientAuth,
    ): PeerCertificates {
        if (auth == ClientAuth.None) return PeerCertificates.Anonymous
        var certificate: dynamic = socket.getPeerCertificate(true)
        if (certificate?.raw == null) return PeerCertificates.Anonymous
        val chain = ArrayList<ReadBuffer>()
        var selfSigned = false
        // `issuerCertificate` links to the next certificate, and a self-signed one to itself.
        while (certificate?.raw != null && chain.size < MAX_CHAIN) {
            chain += PlatformBuffer.wrapNodeBuffer(certificate.raw)
            val issuer: dynamic = certificate.issuerCertificate
            if (issuer == null || issuer === certificate || issuer.raw == null || sameBytes(issuer.raw, certificate.raw)) {
                selfSigned = issuer != null && issuer.raw != null
                break
            }
            certificate = issuer
        }
        // Node ends the chain with the trust anchor it matched, which the client did not send: reported, it would not be "what it presented".
        if (selfSigned && chain.size > 1) chain.removeAt(chain.size - 1)
        return PeerCertificates.Presented(chain)
    }

    private fun sameBytes(
        a: dynamic,
        b: dynamic,
    ): Boolean = js("a.equals(b)") as Boolean

    private const val MAX_CHAIN = 16
}
