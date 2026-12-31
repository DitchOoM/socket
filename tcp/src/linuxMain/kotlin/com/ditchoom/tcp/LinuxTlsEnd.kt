@file:OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Sni
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.fault
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.PeerCertificatesHeld
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.*
import platform.posix.memcpy

/**
 * One connection's TLS state in the library ([ssl]), made ready for its side of the handshake, and what that side makes of how the handshake
 * ended. It moves no bytes: whoever drives [ssl] does, with one call on it at a time.
 */
internal sealed interface LinuxTlsEnd {
    val ssl: CPointer<SSL>

    /** What is known of the peer once the handshake is done. */
    val proof: PeerProof

    /** Once the handshake is done: what it settled. */
    fun settled(): Tls.Negotiated

    /** Why the call that just failed with [error] (an `SSL_ERROR_` value) ended the handshake: reads this thread's error queue, so once, and at once. */
    fun refusal(error: Int): TransportException

    /**
     * What this side makes of the peer whose certificate holds the handshake (`SSL_ERROR_WANT_CERTIFICATE_VERIFY`); a [ServerVerdict.Last] is told
     * to the library, and the next call of the handshake goes on with it.
     */
    fun judge(): ServerVerdict

    /** Tells the library what the app's verifiers said, where [judge] left it to them. */
    fun settle(verdict: ServerVerdict.Last)

    /** Once, when no call on [ssl] is under way or will be made. */
    fun free()

    /** The dialing side: checks the server as [config] says. */
    class Client private constructor(
        override val ssl: CPointer<SSL>,
        private val config: TlsConfig,
        private val to: Dial,
        private val session: LinuxTlsSession,
    ) : LinuxTlsEnd {
        /** What was told to the library last. */
        private var verdict: ServerVerdict.Last = ServerVerdict.Accepted

        override fun judge(): ServerVerdict =
            session.context.server.judge(ssl, to.identity.certificateHost).also {
                when (it) {
                    is ServerVerdict.Last -> settle(it)
                    is ServerVerdict.UpToTheApp -> Unit
                }
            }

        override fun settle(verdict: ServerVerdict.Last) {
            this.verdict = verdict
            val told =
                when (verdict) {
                    ServerVerdict.Accepted -> ssl_server_accepted(ssl)
                    is ServerVerdict.Refused -> ssl_server_refused(ssl, verdict.alert)
                }
            // Without a verdict the library would hold the handshake for ever.
            if (told != 1) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SslObject))
        }

        override val proof: PeerProof get() = PeerProof.atHandshakeEnd(TlsVersion.ofWire(SSL_version(ssl)), config.certificateCheck)

        override fun settled(): Tls.Negotiated {
            session.handshakeDone(ssl)
            val version = TlsVersion.ofWire(SSL_version(ssl))
            return Tls.Negotiated(alpnSettled(), version, resumptionOf(ssl, version))
        }

        /** The answer to the offer: the protocol the server picked, which the library has checked was offered. */
        private fun alpnSettled(): ProtocolNegotiation {
            val picked = alpnPicked(ssl)
            return if (picked.isEmpty()) config.noneAgreed() else config.agreedOn(picked)
        }

        override fun refusal(error: Int): TransportException {
            if (ssl_peer_refused_alpn() != 0) {
                return TransportException(
                    TransportFailure.Tls.NoApplicationProtocol(config.applicationProtocols),
                    Exception(getOpenSSLError()),
                )
            }
            when (val told = verdict) {
                ServerVerdict.Accepted -> Unit
                is ServerVerdict.Refused -> return TransportException(told.failure)
            }
            // A login page or a proxy that answers in plain HTTP, say. It presented no certificate, so it is not the server.
            if (ssl_peer_speaks_no_tls() != 0) {
                return TransportException(
                    TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                    Exception(getOpenSSLError()),
                )
            }
            return TransportException(
                heardAlert().fault(TlsIoPhase.Handshake) {
                    TlsFault.HandshakeFailed(PlatformDetail.Text("SSL handshake failed: ${getOpenSSLError()} (error=$error)"))
                },
            )
        }

        override fun free() {
            SSL_free(ssl)
            session.release()
        }

        companion object {
            /** Ready to say hello to [to]: its name, its checks, its offer, and the session it may resume. */
            fun to(
                to: Dial,
                config: TlsConfig,
                contexts: LinuxTlsContexts,
            ): Client {
                OPENSSL_init_ssl(0u, null)
                val session = LinuxTlsSession(contexts.of(config), TlsPeer.of(to.identity, to.primaryPort, config))
                try {
                    val ssl = SSL_new(session.context.pointer) ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SslObject))
                    try {
                        return Client(ssl, config, to, session).also { it.prepare() }
                    } catch (e: Throwable) {
                        SSL_free(ssl)
                        throw e
                    }
                } catch (e: Throwable) {
                    session.release()
                    throw e
                }
            }
        }

        private fun prepare() {
            val identity = to.identity
            session.resumeOn(ssl)

            // Mutual TLS: this connection's own certificate and key (the shared context holds none).
            when (val presented = config.clientIdentity) {
                is ClientIdentityUse.Presents -> useIdentity(presented.identity, null, ssl)
                ClientIdentityUse.None -> Unit
            }

            // SNI is a DNS name only (RFC 6066 section 3): an IP literal sends none, and its certificate is matched by IP below.
            when (val sni = identity.sni) {
                is Sni.Name -> ssl_set_hostname(ssl, sni.name.ascii)
                else -> Unit
            }

            // SSL_VERIFY_PEER alone checks the chain: a trusted certificate of another host would pass. The C wrapper tells a name from an
            // address with inet_pton, which parses neither "[::1]" nor "fe80::1%en0": it is given the host as a certificate names it.
            val check = config.certificateCheck
            if (check is CertificateCheck.Required && check.hostname == HostnameCheck.Required) {
                if (ssl_set_verify_host(ssl, identity.certificateHost) != 1) {
                    throw TransportException(TlsFault.SetupFailed(TlsSetupStep.HostnameVerification))
                }
            }

            val offer = config.applicationProtocols
            if (offer.isNotEmpty() && offerAlpn(offer) != 0) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.AlpnOffer))
        }

        /** Offers [offer] in ALPN's wire form: each name's UTF-8 octets after one length octet. 0 on success. */
        private fun offerAlpn(offer: List<ApplicationProtocol>): Int =
            memScoped {
                var total = 0
                for (protocol in offer) total += 1 + protocol.octets
                val wire = allocArray<UByteVar>(total)
                var at = 0
                for (protocol in offer) {
                    wire[at++] = protocol.octets.toUByte()
                    memcpy(wire + at, protocol.name.cstr.getPointer(this), protocol.octets.convert())
                    at += protocol.octets
                }
                SSL_set_alpn_protos(ssl, wire, total.convert())
            }
    }

    /** The accepting side, under what the listener's connections share ([tls], held until [free]). */
    class Server private constructor(
        override val ssl: CPointer<SSL>,
        private val tls: LinuxServerTls,
        /** Where a client's certificates are handed out in. */
        private val memory: BufferFactory,
    ) : LinuxTlsEnd {
        override val proof: PeerProof get() = PeerProof.None

        /** The library judges a client's chain by itself and never holds a handshake for it. */
        override fun judge(): ServerVerdict = throw TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(standingOf(ssl))))

        override fun settle(verdict: ServerVerdict.Last) = Unit

        private var presented = PeerCertificatesHeld.NotReported

        override fun settled(): Tls.Negotiated {
            val version = TlsVersion.ofWire(SSL_version(ssl))
            val alpn = serverAlpn()
            presented = PeerCertificatesHeld.of(clientCertificates())
            return Tls.Negotiated(alpn, version, resumptionOf(ssl, version), presented)
        }

        /** What this side picked, or why it picked nothing: the client offered none, or offered some the server has none of. */
        private fun serverAlpn(): ProtocolNegotiation {
            val picked = alpnPicked(ssl)
            if (picked.isNotEmpty()) {
                return ProtocolNegotiation.Agreed(
                    tls.config.applicationProtocols.firstOrNull { it.name == picked }
                        ?: throw TransportException(TlsFault.ApplicationProtocolNotOffered(picked)),
                )
            }
            return if (ssl_client_offered_alpn(ssl) != 0) ProtocolNegotiation.NotNegotiated else ProtocolNegotiation.NotOffered
        }

        /** The client's chain as DER, leaf first; anonymous when none was asked for or none came. */
        private fun clientCertificates(): PeerCertificates {
            if (tls.config.clientAuth == ClientAuth.None) return PeerCertificates.Anonymous
            val count = ssl_peer_certificate_count(ssl)
            if (count == 0) return PeerCertificates.Anonymous
            return memScoped {
                val scratch = allocArray<UByteVar>(MAX_CERTIFICATE_DER)
                PeerCertificates.Presented(
                    List(count) { index ->
                        val length = ssl_peer_certificate_der(ssl, index, scratch, MAX_CERTIFICATE_DER)
                        if (length < 0) throw TransportException(TlsFault.CertificateTooLarge(MAX_CERTIFICATE_DER.bytes))
                        val der = memory.allocate(length.bytes)
                        // per-byte: once a connection, for a client's certificate of a few KiB
                        for (i in 0 until length) der.writeByte(scratch[i].toByte())
                        der.resetForRead()
                        der
                    },
                )
            }
        }

        override fun refusal(error: Int): TransportException {
            val kind = ssl_server_failure_kind()
            val refusedChain = ssl_verify_failed_now() != 0
            val heard = heardAlert()
            val detail = getOpenSSLError()
            return when {
                kind == NO_COMMON_PROTOCOL ->
                    TransportException(TransportFailure.Tls.NoApplicationProtocol(tls.config.applicationProtocols), Exception(detail))
                kind == NO_CLIENT_CERTIFICATE ->
                    TransportException(
                        TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                        Exception(detail),
                    )
                refusedChain ->
                    TransportException(
                        TransportFailure.Tls.ClientCertificateRejected(
                            PeerCertificateRejection.ChainNotVerified(
                                serverName = "the client",
                                verdict = verdictOf(SSL_get_verify_result(ssl)),
                                trustStore = tls.trustStore,
                                chain = presentedChain(ssl),
                            ),
                        ),
                        Exception(detail),
                    )
                else ->
                    TransportException(
                        heard.fault(
                            TlsIoPhase.Handshake,
                        ) { TlsFault.HandshakeFailed(PlatformDetail.Text("SSL handshake failed: $detail")) },
                    )
            }
        }

        override fun free() {
            presented.letGo()
            SSL_free(ssl)
            tls.release()
        }

        companion object {
            fun of(
                tls: LinuxServerTls,
                memory: BufferFactory,
            ): Server {
                if (!tls.hold()) throw TransportException(com.ditchoom.transport.ClosedFault.Closed)
                val ssl =
                    SSL_new(tls.pointer) ?: run {
                        tls.release()
                        throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SslObject))
                    }
                return Server(ssl, tls, memory)
            }

            /** `ssl_server_failure_kind`'s answers. */
            private const val NO_CLIENT_CERTIFICATE = 1
            private const val NO_COMMON_PROTOCOL = 2
        }
    }
}

/** The protocol ALPN settled on, empty when none. */
private fun alpnPicked(ssl: CPointer<SSL>): String =
    memScoped {
        val picked = alloc<CPointerVar<UByteVar>>()
        val length = alloc<UIntVar>()
        SSL_get0_alpn_selected(ssl, picked.ptr, length.ptr)
        val octets = length.value.toInt()
        val name = picked.value
        if (octets == 0 || name == null) return@memScoped ""
        val terminated = allocArray<ByteVar>(octets + 1)
        memcpy(terminated, name, octets.convert())
        terminated[octets] = 0
        terminated.toKString()
    }

/** Whether [ssl]'s completed handshake at [version] resumed a session: TLS 1.3 resumes only from a ticket's PSK. */
private fun resumptionOf(
    ssl: CPointer<SSL>,
    version: TlsVersion,
): TlsResumption =
    when {
        SSL_session_reused(ssl) != 1 -> TlsResumption.Full
        version == TlsVersion.Tls13 || SSL_SESSION_has_ticket(SSL_get_session(ssl)) == 1 -> TlsResumption.Ticket
        else -> TlsResumption.SessionId
    }

/** Where the handshake or the connection of [ssl] stands, in the library's words. */
internal fun standingOf(ssl: CPointer<SSL>): String = SSL_state_string_long(ssl)?.toKString() ?: "unknown"

/** Why X509 verification refused the chain: [code] is `SSL_get_verify_result`'s `X509_V_ERR_*`. */
internal fun verdictOf(code: Long): ChainVerdict {
    val text = X509_verify_cert_error_string(code)?.toKString() ?: "X509 verify error $code"
    val fault =
        when (code.toInt()) {
            X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT, X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT_LOCALLY,
            X509_V_ERR_DEPTH_ZERO_SELF_SIGNED_CERT, X509_V_ERR_SELF_SIGNED_CERT_IN_CHAIN,
            X509_V_ERR_UNABLE_TO_VERIFY_LEAF_SIGNATURE,
            -> ChainFault.UntrustedIssuer
            X509_V_ERR_CERT_HAS_EXPIRED -> ChainFault.Expired
            X509_V_ERR_CERT_NOT_YET_VALID -> ChainFault.NotYetValid
            X509_V_ERR_HOSTNAME_MISMATCH, X509_V_ERR_IP_ADDRESS_MISMATCH, X509_V_ERR_EMAIL_MISMATCH -> ChainFault.NameMismatch
            else -> ChainFault.Other
        }
    return ChainVerdict(fault, PlatformVerifyError.X509(code.toInt(), text))
}

/** The chain the peer presented, leaf first: each certificate's subject and issuer, no key material. */
internal fun presentedChain(ssl: CPointer<SSL>): PresentedChain =
    memScoped {
        val length = ssl_peer_chain_length(ssl)
        if (length < 0) return PresentedChain.NotReported
        val name = allocArray<ByteVar>(NAME_LENGTH)

        fun nameAt(
            index: Int,
            issuer: Int,
        ): String = if (ssl_peer_chain_name(ssl, index, issuer, name, NAME_LENGTH) == 0) name.toKString() else "(unreadable)"
        PresentedChain.Certificates(List(length) { PresentedCertificate(subject = nameAt(it, 0), issuer = nameAt(it, 1)) })
    }

/** Room for one certificate name, as `X509_NAME_oneline` writes it. */
private const val NAME_LENGTH = 512

/** The most a client certificate's DER may take. */
private const val MAX_CERTIFICATE_DER = 65536
