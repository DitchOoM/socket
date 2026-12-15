package com.ditchoom.tcp

import com.ditchoom.io.LocalStall
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityPlain
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainAndName
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainOnly
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsUnchecked
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.tcp.nwhelpers.nw_helper_force_cancel
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_protocol
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_version
import com.ditchoom.tcp.nwhelpers.nw_helper_unsatisfied_reason
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TcpOption
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsResumption
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.agreedOn
import com.ditchoom.transport.candidatesFor
import com.ditchoom.transport.certificateHost
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.noneAgreed
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNumber
import platform.Network.nw_connection_t
import kotlin.concurrent.AtomicInt

/**
 * Client socket implementation using Apple's Network.framework.
 *
 * Supports both plain TCP and TLS connections with zero-copy data transfer.
 * TLS is derived from [TransportConfig.tls] in [open].
 */
@OptIn(ExperimentalForeignApi::class)
class NWClientSocketWrapper internal constructor(
    config: TransportConfig,
    private val anchors: TrustAnchors,
) : NWSocketWrapper(config),
    ClientToServerSocket {
    constructor(config: TransportConfig = TransportConfig.Default) : this(config, TrustAnchors.System)

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: Tls = Tls.None
        private set

    override val tls: Tls get() = handshake

    // C API nw_connection_state_t values:
    // 0=invalid/setup, 1=waiting, 2=preparing, 3=ready, 4=failed, 5=cancelled
    override suspend fun open(
        port: Int,
        hostname: String?,
    ) {
        val identity = config.tls?.clientIdentity?.toNwIdentity(forServer = false)
        val host = hostname ?: "localhost"
        val ready =
            when (val resolution = config.nameResolution) {
                // Network.framework resolves the name and races the families itself (RFC 8305).
                NameResolution.Platform -> connectTo(host, port, host, identity)
                // TLS sends the name, not the literal, and checks the certificate against it.
                is NameResolution.Via ->
                    connectRace(
                        candidates = resolution.candidatesFor(host),
                        pacing = config.connectPacing,
                        verdict = AttemptVerdict::of,
                        close = { it.release.abort() },
                    ) { candidate -> connectTo(candidate.ip, port, host, identity) }
            }
        config.tls?.let { tls ->
            handshake =
                try {
                    nwHandshake(ready.conn, tls)
                } catch (e: Throwable) {
                    ready.release.abort()
                    throw e
                }
        }
        adopt(ready.conn, ready.release)
        this.closedLocally = false
        this.connectionReady = true
    }

    /**
     * The server's `no_application_protocol` alert (RFC 7301 §3.2), or null for another failure. Security reports
     * that alert only as the generic errSSLFatalAlert: every other alert TLS 1.3 defines has a code of its own.
     */
    private fun alpnRefusal(
        errorDomain: Int,
        errorCode: Int,
    ): NoApplicationProtocolException? {
        val offered = config.tls?.applicationProtocols.orEmpty()
        return if (errorDomain == SocketErrorTypeTls && errorCode == ERR_SSL_FATAL_ALERT && offered.isNotEmpty()) {
            NoApplicationProtocolException(offered)
        } else {
            null
        }
    }

    /** What [conn]'s completed TLS handshake settled, read from its Security metadata. */
    private fun nwHandshake(
        conn: nw_connection_t,
        tls: TlsConfig,
    ): Tls.Negotiated {
        val picked = nw_helper_tls_negotiated_protocol(conn)
        val negotiation = if (picked.isNullOrEmpty()) tls.noneAgreed() else tls.agreedOn(picked)
        // Network.framework's Security metadata says nothing of resumption.
        return Tls.Negotiated(negotiation, TlsVersion.ofWire(nw_helper_tls_negotiated_version(conn)), TlsResumption.Unreported)
    }

    /** A connection that reached ready, and what releases it. */
    private class ReadyConnection(
        val conn: nw_connection_t,
        val release: NwConnectionRelease,
    )

    /**
     * One connect to [endpoint], a name or a literal; [hostname] is the name TLS sends and checks, and what errors name.
     * The ready connection is returned, not adopted; one that failed or was cancelled is cancelled here.
     */
    private suspend fun connectTo(
        endpoint: String,
        port: Int,
        hostname: String,
        identity: Any?,
    ): ReadyConnection {
        val tlsConfig = config.tls
        val useTls = tlsConfig != null
        val trace = NwStateTrace("NW TCP connect to $endpoint:$port (tls=$useTls)")
        trace.mark("create begun")
        val conn =
            nw_helper_create_tcp_connection(
                host = endpoint,
                port = port.toUShort(),
                // The host as a certificate names it: an address without its brackets and zone (the SSL policy's host must parse as
                // one, or it is matched as a DNS name and an IP SAN never covers it), a name in A-labels without its root dot.
                server_name = certificateHost(hostname),
                security = connectionSecurity(tlsConfig),
                anchor_certificates =
                    when (anchors) {
                        TrustAnchors.System -> null
                        is TrustAnchors.Only -> anchors.certificates
                    },
                timeout_seconds = config.connectTimeout.inWholeSeconds.toInt(),
                // Honor TcpOption.NoDelay like the JVM/Node/Linux paths do.
                // null (unset) keeps the platform default (Nagle on).
                no_delay = NSNumber(bool = TcpOption.NoDelay in config.io.options),
                alpn = tlsConfig?.applicationProtocols?.map { it.name },
                identity = identity,
            ) ?: throw SocketIOException("Failed to create NW connection")
        trace.mark("created")

        try {
            // Network.framework's own connection timeout (set in create_tcp_parameters) covers the TCP
            // handshake only. A TLS handshake has no bound there: a peer that accepts TCP and then says
            // nothing holds the connection in `preparing` for as long as the peer stays silent. So the
            // whole establishment, TCP and TLS together, is bounded here — the same bound the JVM and
            // Linux connects put on their TLS handshake.
            withTimeoutOrNull(config.connectTimeout) { awaitReady(conn, hostname, trace) }
                ?: run {
                    trace.mark("connect timeout (${config.connectTimeout}) elapsed")
                    throw SocketTimeoutException(
                        TimeoutContext.Connect(config.connectTimeout, hostname, port),
                        LocalStall.Unsupported,
                        hostname,
                        port,
                    )
                }
        } catch (e: Throwable) {
            nw_helper_force_cancel(conn)
            // A failed connect carries its NW timeline; a cancellation is the caller's, not ours to annotate.
            if (e !is kotlinx.coroutines.CancellationException) e.addSuppressed(NwStateTimeline(trace.render()))
            throw e
        }
        // The connect's handler captures its continuation, which reaches this socket. Network.framework
        // keeps the handler for the connection's life, so a ready connection gets one that holds the trace
        // only; otherwise a socket the caller drops is never collectable and its connection never released.
        val release = NwConnectionRelease(conn)
        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
            trace.connectionState("client", state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
            if (state == 4) release.failed()
        }
        return ReadyConnection(conn, release)
    }

    /** Suspends until [conn] is ready; a waiting, failed or cancelled connection resumes with its error. */
    private suspend fun awaitReady(
        conn: nw_connection_t,
        hostname: String,
        trace: NwStateTrace,
    ) = suspendCancellableCoroutine<Unit> { continuation ->
        // NW calls the handler on a concurrent queue, so two state changes (a TLS `waiting`, then the
        // `cancelled` our own cleanup causes) can run at once: claim the single resume atomically.
        val resumed = AtomicInt(0)

        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
            trace.connectionState("client", state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
            val outcome: Result<Unit>? =
                when (state) {
                    3 -> Result.success(Unit) // ready
                    // waiting or failed: the user's settings first, since a denied app also sees no route
                    1, 4 ->
                        Result.failure(
                            when (val withheld = withheldAccess(nw_helper_unsatisfied_reason(conn))) {
                                WithheldAccess.None ->
                                    alpnRefusal(errorDomain, errorCode)
                                        ?: mapSocketException(errorDomain, errorDesc, hostname = hostname, errorCode = errorCode)
                                is WithheldAccess.Known -> withheld.connectFailure(hostname)
                            },
                        )
                    5 -> Result.failure(SocketIOException(errorDesc ?: "Connection cancelled")) // cancelled
                    else -> null
                }
            if (outcome != null && resumed.compareAndSet(0, 1)) continuation.resumeWith(outcome)
        }

        nw_helper_start(conn)
        trace.mark("started")
    }
}

/** Security's errSSLFatalAlert (SecBase.h): the peer sent a fatal alert Security has no code of its own for. */
private const val ERR_SSL_FATAL_ALERT = -9802

/** The shim's ConnectionSecurity constant for a connection with [tls], or none. */
@OptIn(ExperimentalForeignApi::class)
private fun connectionSecurity(tls: TlsConfig?): Int =
    if (tls == null) {
        ConnectionSecurityPlain
    } else {
        when (val check = tls.certificateCheck) {
            CertificateCheck.Skipped -> ConnectionSecurityTlsUnchecked
            is CertificateCheck.Required ->
                when (check.hostname) {
                    HostnameCheck.Required -> ConnectionSecurityTlsChainAndName
                    HostnameCheck.Skipped -> ConnectionSecurityTlsChainOnly
                }
        }
    }
