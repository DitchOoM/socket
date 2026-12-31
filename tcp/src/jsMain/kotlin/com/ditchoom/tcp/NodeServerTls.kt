@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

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
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.PeerCertificatesHeld
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.time.Duration
import kotlin.time.Instant

/** What a Node `tls.Server` needs from a [TlsServerConfig], and what it reports about a connection that finished or failed its handshake. */
internal object NodeServerTls {
    /**
     * The options of `tls.createServer`: the identity (read once, here, by Node), the ALPN preference, the minimum version, and
     * the client-certificate policy. A required client certificate is checked by Node itself (`requestCert` and
     * `rejectUnauthorized`); an optional one is requested and judged after the handshake, because a client without one must still be served.
     * What [judge] has to say comes after the handshake for both ([refusalAfterHandshake]). Throws
     * [com.ditchoom.transport.TransportFailure.Tls.IdentityUnusable] for an identity Node cannot use.
     */
    fun options(
        config: TlsServerConfig,
        handshakeTimeout: Duration,
        judge: ClientJudge,
    ): dynamic {
        val options: dynamic = js("({})")
        val roots = trustOf(config.clientAuth)?.let(::trustRoots)
        // The identity is found unusable here, at bind, not at the first connection.
        // tls.Server builds its own context from these options (it takes no `secureContext`): checked once by a context made here.
        NodeIdentity.context(config.identity) { if (roots != null) it.ca = roots }
        NodeIdentity.applyTo(config.identity, options)
        if (roots != null) options.ca = roots
        stateMinimumTlsVersion(options, config.minimumVersion)
        refuseRenegotiation(options)
        if (judge is ClientJudge.Walk) resumeNothing(options)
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

    private fun trustOf(auth: ClientAuth): TrustedRoots? =
        when (auth) {
            ClientAuth.None -> null
            is ClientAuth.Optional -> auth.trust
            is ClientAuth.Required -> auth.trust
        }

    /** The CAs a client's certificate is checked against: the authorities the config names, this process's, or both. */
    private fun trustRoots(trust: TrustedRoots): Array<String>? =
        when (trust) {
            TrustedRoots.System -> systemCaCertificates
            is TrustedRoots.Only -> trust.certificates.toTypedArray()
            is TrustedRoots.SystemAnd -> (systemCaCertificates ?: tlsRootCertificates()) + trust.certificates
        }

    /** Who decides that a client's certificate leads to an authority that [config] names. Asked at bind, as the identity is. */
    fun judgeFor(config: TlsServerConfig): ClientJudge {
        val trust = trustOf(config.clientAuth)
        if (trust == null || config.identity !is TlsIdentity.Pkcs12) return ClientJudge.Node
        return ClientJudge.Walk(NodeTrust.Process.listed(trust))
    }

    /** What the client behind [socket] sent, to be asked once ([sentCertificates]); nothing where the server asked for none. */
    fun sentBy(
        socket: Socket,
        auth: ClientAuth,
    ): List<NodeCertificate> = if (auth == ClientAuth.None) emptyList() else socket.sentCertificates()

    /**
     * The judgement of a client whose handshake Node completed, by what it [sent]. An [ClientAuth.Optional] server serves one that sent
     * nothing and refuses one whose certificate is not trusted. Null serves it.
     */
    fun refusalAfterHandshake(
        socket: dynamic,
        auth: ClientAuth,
        sent: List<NodeCertificate>,
        judge: ClientJudge,
        now: Instant,
    ): TransportException? {
        if (auth == ClientAuth.None) return null
        if (sent.isEmpty()) return if (auth is ClientAuth.Required) noCertificate() else null
        if (socket.authorized != true) return rejection(socket.authorizationError, null, auth)
        return when (judge) {
            ClientJudge.Node -> null
            is ClientJudge.Walk ->
                try {
                    when (CheckedPath.of(sent, judge.roots, now, CertificateUse.Client)) {
                        is CheckedPath.Found -> null
                        CheckedPath.None -> rejection(NO_ISSUER, null, auth)
                    }
                } catch (e: Throwable) {
                    // Thrown out of an event of Node's it would end the process; and a client that could not be judged did not pass.
                    TransportException(TlsFault.Platform(PlatformDetail.Text("the client's certificate could not be judged: $e")))
                }
        }
    }

    private fun noCertificate() =
        TransportException(TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate))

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
            return noCertificate()
        }
        val upper = code.uppercase()
        val fault =
            when {
                isNodeChainCode(upper) -> nodeChainFault(upper)
                config == null -> ChainFault.Other
                else -> return null
            }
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
    private fun trustUsed(auth: ClientAuth): TrustStoreUsed =
        when (trustOf(auth)) {
            is TrustedRoots.Only -> TrustStoreUsed.SuppliedAnchors
            is TrustedRoots.SystemAnd -> TrustStoreUsed.SystemAndSupplied
            TrustedRoots.System, null -> TrustStoreUsed.NotReported
        }

    /** What the handshake of [socket] settled, with what the client [sent]. */
    fun negotiated(
        socket: dynamic,
        config: TlsServerConfig,
        sent: List<NodeCertificate>,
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
        return Tls.Negotiated(alpn, version, resumption, PeerCertificatesHeld.of(peerCertificates(sent)))
    }

    private fun peerCertificates(sent: List<NodeCertificate>): PeerCertificates =
        if (sent.isEmpty()) PeerCertificates.Anonymous else PeerCertificates.Presented(sent.map { it.der() })

    /** What Node says of a chain that leads to no authority it was given. */
    private const val NO_ISSUER = "UNABLE_TO_GET_ISSUER_CERT_LOCALLY"
}

/** Who decides that a client's certificate leads to an authority the server names. */
internal sealed interface ClientJudge {
    /** Node, which was given these authorities and no other. */
    data object Node : ClientJudge

    /**
     * Node and we: it also trusts the authorities in the server's own PKCS#12 store, so the path to one of [roots] is walked here
     * ([CheckedPath]). A session does not keep what the client sent beside its own certificate, so such a server resumes none.
     */
    class Walk(
        val roots: NodeRoots,
    ) : ClientJudge
}
