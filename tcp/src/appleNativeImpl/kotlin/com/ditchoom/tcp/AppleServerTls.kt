package com.ditchoom.tcp

import com.ditchoom.buffer.NSDataBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.forAccepted
import com.ditchoom.tcp.nwhelpers.ServerClientAuthNone
import com.ditchoom.tcp.nwhelpers.ServerClientAuthRequired
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tls_listener
import com.ditchoom.tcp.nwhelpers.nw_helper_force_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_remote_port
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_protocol
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_version
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_peer_certificates
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.Network.nw_connection_t
import platform.Network.nw_listener_t
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference

/** What a bound TLS server shares between its connections: its [config] and the Security identity it presents. */
@OptIn(ExperimentalForeignApi::class)
internal class AppleServerTls private constructor(
    val config: TlsServerConfig,
    private val identity: Any,
    private val clientAnchorsPem: NSData?,
) {
    /** Whether a client that presents no certificate is refused. */
    val requiresClientCertificate: Boolean get() = config.clientAuth is ClientAuth.Required

    /** The roots a client certificate is checked against. */
    val clientTrust: TrustStoreUsed
        get() = if (clientAnchorsPem == null) TrustStoreUsed.SystemAnchors else TrustStoreUsed.SuppliedAnchors

    fun createListener(
        port: Int,
        options: TcpOptions,
        host: String,
        ipVersion: Int,
    ): nw_listener_t =
        nw_helper_create_tls_listener(
            port = port,
            identity = identity,
            alpn = config.applicationProtocols.map { it.name },
            min_minor = if (config.minimumVersion == MinimumTlsVersion.Tls13) 3 else 2,
            client_auth = if (requiresClientCertificate) ServerClientAuthRequired else ServerClientAuthNone,
            client_anchors_pem = clientAnchorsPem,
            no_delay = options.noDelay,
            keep_alive = options.keepAlive,
            host = host,
            ip_version = ipVersion,
        )

    /** The TLS state of a connection whose handshake [conn] completed. */
    @OptIn(InternalSocketApi::class)
    fun negotiated(conn: nw_connection_t): Tls.Negotiated {
        val picked = nw_helper_tls_negotiated_protocol(conn)
        val offer = config.applicationProtocols
        val negotiation =
            when {
                !picked.isNullOrEmpty() ->
                    ProtocolNegotiation.Agreed(
                        offer.firstOrNull { it.name == picked }
                            ?: throw TransportException(TlsFault.ApplicationProtocolNotOffered(picked)),
                    )
                offer.isEmpty() -> ProtocolNegotiation.NotOffered
                else -> ProtocolNegotiation.NotNegotiated
            }
        val peer =
            if (config.clientAuth == ClientAuth.None) {
                PeerCertificates.NotReported
            } else {
                nw_helper_tls_peer_certificates(conn)
                    ?.let { chain ->
                        PeerCertificates.Presented(
                            chain.map<Any?, ReadBuffer> { NSDataBuffer(it as NSData, com.ditchoom.buffer.ByteOrder.BIG_ENDIAN) },
                        )
                    }
                    ?: PeerCertificates.Anonymous
            }
        // Network.framework's Security metadata says nothing of resumption.
        return Tls.Negotiated(negotiation, TlsVersion.ofWire(nw_helper_tls_negotiated_version(conn)), TlsResumption.Unreported, peer)
    }

    companion object {
        /**
         * The server TLS of [config], its identity made. Throws [TlsIdentityException] for an identity that cannot be used or a
         * config Network.framework cannot serve: [ClientAuth.Optional] has no Network.framework switch (the Security option that
         * would ask for a certificate without requiring one is unavailable on every Apple platform), and it is refused rather
         * than served as `None` or `Required`.
         */
        suspend fun of(config: TlsServerConfig): AppleServerTls {
            val anchors =
                when (val auth = config.clientAuth) {
                    ClientAuth.None -> null
                    is ClientAuth.Optional ->
                        throw TransportException(
                            TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ClientAuthOptionalUnsupported),
                            UnsupportedOperationException(
                                "ClientAuth.Optional is not available through Network.framework; use None or Required",
                            ),
                        )
                    is ClientAuth.Required ->
                        when (val trust = auth.trust) {
                            ClientTrust.System -> null
                            is ClientTrust.Anchors -> trust.pem.toNSData()
                        }
                }
            return AppleServerTls(config, config.identity.toNwIdentity(forServer = true), anchors)
        }
    }
}

/**
 * The handshakes a TLS listener has in flight. Network.framework completes each connection's handshake before it reports it
 * ready, so a connection is handed to the server's collector when it is ready, refused when it fails or does not become ready
 * in [TcpConfig.connectTimeout], and closed unread when [MAX_PENDING_HANDSHAKES] are already in flight. A refusal is told
 * to the observer as [HandshakeRefused]; the listener goes on.
 */
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
internal class AppleServerHandshakes(
    private val config: TcpConfig,
    private val serverPort: () -> Int,
) {
    private val timers = CoroutineScope(Dispatchers.Default)
    private val pending = AtomicInt(0)

    fun accept(
        conn: nw_connection_t,
        tls: AppleServerTls,
        channel: Channel<NWSocketWrapper>,
    ) {
        val remote = nw_helper_remote_port(conn)
        if (pending.addAndGet(1) > MAX_PENDING_HANDSHAKES) {
            pending.addAndGet(-1)
            nw_helper_force_cancel(conn)
            return
        }
        val settled = AtomicInt(0)
        val timer = AtomicReference<Job?>(null)
        val release = NwConnectionRelease(conn)

        // Exactly one of ready, failed and timed out settles the connection.
        fun settle(): Boolean {
            if (!settled.compareAndSet(0, 1)) return false
            pending.addAndGet(-1)
            timer.value?.cancel()
            return true
        }
        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, _ ->
            when (state) {
                3 ->
                    if (settle()) {
                        val socket =
                            try {
                                NWAcceptedTlsSocket(config.forAccepted(), tls.negotiated(conn)).also {
                                    it.adopt(conn, release)
                                    it.connectionReady = true
                                }
                            } catch (e: TransportException) {
                                if (e.failure !is TransportFailure.Tls) throw e
                                release.cancelGracefully()
                                refused(remote, e)
                                null
                            }
                        socket?.let { channel.handOut(it) }
                    }
                1, 4, 5 ->
                    if (settle()) {
                        release.cancelGracefully()
                        refused(remote, refusalOf(tls, errorDomain, errorCode, errorDesc))
                    } else if (state == 4) {
                        release.failed(
                            NWSocketWrapper.mapSocketException(errorDomain, errorDesc, WhileDialing.Not(SocketOperation.Write), errorCode),
                        )
                    }
            }
        }
        timer.value =
            timers.launch {
                val clock = config.clocks.monotonic
                clock.sleepUntil(clock.now().after(config.connectTimeout))
                if (settle()) {
                    release.abort()
                    refused(remote, TransportException(TlsFault.HandshakeTimedOut(config.connectTimeout)))
                }
            }
        nw_helper_start(conn)
    }

    private fun refused(
        remote: Int,
        failure: TransportException,
    ) {
        config.watch.tell { HandshakeRefused(remote, failure, Where.Server(serverPort())) }
    }

    /** What Network.framework's failure of a handshake means for a server that [tls] describes. */
    private fun refusalOf(
        tls: AppleServerTls,
        errorDomain: Int,
        errorCode: Int,
        errorDesc: String?,
    ): TransportException {
        val message = errorDesc ?: "TLS handshake failed"
        if (errorDomain != SocketErrorTypeTls ||
            !tls.requiresClientCertificate
        ) {
            return TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(message)))
        }
        return when (errorCode) {
            // The client sent no certificate: Security reports the alert as a certificate required, or a failed handshake.
            ERR_SSL_CERTIFICATE_REQUIRED, ERR_SSL_HANDSHAKE_FAIL ->
                TransportException(
                    TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                )
            in SEC_TRUST_REFUSALS ->
                TransportException(
                    TransportFailure.Tls.ClientCertificateRejected(
                        PeerCertificateRejection.ChainNotVerified(
                            serverName = "the client",
                            verdict = ChainVerdict(chainFaultOf(errorCode), PlatformVerifyError.SecTrust(errorCode, message)),
                            trustStore = tls.clientTrust,
                            chain = PresentedChain.NotReported,
                        ),
                    ),
                )
            else -> TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(message)))
        }
    }

    private companion object {
        /** Handshakes a server runs at once; a connection past it is closed before it is read. */
        const val MAX_PENDING_HANDSHAKES = 1024
    }
}

/** An accepted connection whose TLS handshake this server completed. */
@OptIn(ExperimentalForeignApi::class)
internal class NWAcceptedTlsSocket(
    config: TcpConfig,
    override val tls: Tls.Negotiated,
) : NWSocketWrapper(config)

/** Security's `errSSLHandshakeFail` and `errSSLCertificateRequired` (SecBase.h). */
private const val ERR_SSL_HANDSHAKE_FAIL = -9858
private const val ERR_SSL_CERTIFICATE_REQUIRED = -9863
