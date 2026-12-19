package com.ditchoom.tcp

import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Host
import com.ditchoom.address.Dialed
import com.ditchoom.address.Dial
import com.ditchoom.io.LocalStall
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityPlain
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainAndName
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsChainOnly
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityTlsUnchecked
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_protocol
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_version
import com.ditchoom.tcp.nwhelpers.nw_helper_unsatisfied_reason
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TimeoutContext
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsResumption
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.agreedOn
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.noneAgreed
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNumber
import platform.Network.nw_connection_t

/**
 * Client socket implementation using Apple's Network.framework.
 *
 * Supports both plain TCP and TLS connections with zero-copy data transfer.
 * TLS is derived from [TransportConfig.tls] in [open].
 */
@OptIn(ExperimentalForeignApi::class)
internal class NWTcpConnection internal constructor(
    config: TransportConfig,
    private val anchors: TrustAnchors,
) : NWSocketWrapper(config),
    TcpClientConnection {
    constructor(config: TransportConfig = TransportConfig.Default) : this(config, TrustAnchors.System)

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: Tls = Tls.None
        private set

    override val tls: Tls get() = handshake

    // C API nw_connection_state_t values:
    // 0=invalid/setup, 1=waiting, 2=preparing, 3=ready, 4=failed, 5=cancelled
    override suspend fun open(to: Dial) {
        val identity = config.tls?.clientIdentity?.toNwIdentity(forServer = false)
        val ready =
            try {
                connectAll(to, identity)
            } catch (e: Throwable) {
                // A close during the connect cancelled its connections: that is the close's doing, not a failed connect.
                if (closedLocally &&
                    e !is kotlinx.coroutines.CancellationException
                ) {
                    throw SocketClosedException.General("Socket closed during connect")
                }
                throw e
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
        // Closed after the connection was ready and before it was adopted: the close found nothing to end.
        if (closedLocally) {
            ready.release.abort()
            throw SocketClosedException.General("Socket closed during connect")
        }
        this.connectionReady = true
    }

    private suspend fun connectAll(
        to: Dial,
        identity: Any?,
    ): ReadyConnection =
        when (val resolution = config.nameResolution) {
            // Network.framework resolves the name and races the families itself (RFC 8305): endpoints given are dialed as they are.
            NameResolution.Platform ->
                when (to) {
                    is Dial.HostPort -> connectTo(to.host.nwText(), to.port.number, to.identity, Dialed.Target(to), identity)
                    is Dial.Endpoints -> raceEndpoints(to.all, to, identity)
                }
            // TLS sends the name, not the literal, and checks the certificate against it.
            is NameResolution.Via -> raceEndpoints(resolution.endpointsOf(to), to, identity)
        }

    private suspend fun raceEndpoints(
        candidates: List<SocketAddress>,
        to: Dial,
        identity: Any?,
    ): ReadyConnection =
        connectRace(
            candidates = candidates,
            dialedOf = { Dialed.Endpoint(it, to) },
            pacing = config.connectPacing,
            verdict = AttemptVerdict::of,
            close = { it.release.abort() },
        ) { candidate -> connectTo(candidate.ip.toString(), candidate.port.number, to.identity, Dialed.Endpoint(candidate, to), identity) }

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
     * One connect to [endpoint], a name or a literal; [identity] is the host TLS sends and checks, and [dialed] is what errors name.
     * The ready connection is returned, not adopted; one that failed or was cancelled is cancelled here.
     */
    private suspend fun connectTo(
        endpoint: String,
        port: Int,
        identityHost: Host,
        dialed: Dialed,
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
                server_name = identityHost.certificateHost,
                security = connectionSecurity(tlsConfig),
                anchor_certificates =
                    when (anchors) {
                        TrustAnchors.System -> null
                        is TrustAnchors.Only -> anchors.certificates
                    },
                timeout_seconds = config.connectTimeout.inWholeSeconds.toInt(),
                // TcpOption.NoDelay and KeepAlive, as the JVM/Node/Linux paths apply them; a listener's accepted connections take the same.
                no_delay = NSNumber(bool = config.io.noDelay),
                keep_alive = NSNumber(bool = config.io.keepAlive),
                alpn = tlsConfig?.applicationProtocols?.map { it.name },
                identity = identity,
            ) ?: throw SocketIOException("Failed to create NW connection")
        trace.mark("created")
        // One state handler for the connection's whole life, installed before it starts: a `failed` that arrives right after
        // `ready` reaches the release however far the connect has got. It holds the continuation only until the connect settles,
        // so a socket the caller drops is collectable and its connection released.
        val release = NwConnectionRelease(conn)
        val states = ConnectStates(release, trace)
        val attempt = Attempt(release, states::interrupt)
        attempting(attempt)
        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
            states.onState(state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
        }

        try {
            // Network.framework's own connection timeout (set in create_tcp_parameters) covers the TCP
            // handshake only. A TLS handshake has no bound there: a peer that accepts TCP and then says
            // nothing holds the connection in `preparing` for as long as the peer stays silent. So the
            // whole establishment, TCP and TLS together, is bounded here — the same bound the JVM and
            // Linux connects put on their TLS handshake.
            withTimeoutOrNull(config.connectTimeout) {
                states.awaitReady(
                    refusal = { errorDomain, errorCode, errorDesc ->
                        when (val withheld = withheldAccess(nw_helper_unsatisfied_reason(conn))) {
                            WithheldAccess.None ->
                                alpnRefusal(errorDomain, errorCode)
                                    ?: mapSocketException(errorDomain, errorDesc, WhileDialing.To(dialed), errorCode)
                            is WithheldAccess.Known -> withheld.connectFailure(dialed)
                        }
                    },
                    start = { nw_helper_start(conn) },
                )
            }
                ?: run {
                    trace.mark("connect timeout (${config.connectTimeout}) elapsed")
                    throw SocketTimeoutException(TimeoutContext.Connect(config.connectTimeout, dialed), LocalStall.Unsupported)
                }
        } catch (e: Throwable) {
            attempted(attempt)
            release.abort()
            // A failed connect carries its NW timeline; a cancellation is the caller's, not ours to annotate.
            if (e !is kotlinx.coroutines.CancellationException) e.addSuppressed(NwStateTimeline(trace.render()))
            throw e
        }
        attempted(attempt)
        return ReadyConnection(conn, release)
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

/** The text NW dials for this host: a name's ASCII form, or a literal's address with its zone. */
private fun Host.nwText(): String =
    when (this) {
        is Host.Name -> ascii
        is Host.Literal -> address.toString()
    }
