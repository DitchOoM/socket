package com.ditchoom.socket.tcp

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.LocalStall
import com.ditchoom.socket.NameResolution
import com.ditchoom.socket.NoApplicationProtocolException
import com.ditchoom.socket.SocketIOException
import com.ditchoom.socket.SocketTimeoutException
import com.ditchoom.socket.TcpOption
import com.ditchoom.socket.TimeoutContext
import com.ditchoom.socket.Tls
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TlsResumption
import com.ditchoom.socket.TlsVersion
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.agreedOn
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.noneAgreed
import com.ditchoom.socket.nwhelpers.SocketErrorTypeTls
import com.ditchoom.socket.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.socket.nwhelpers.nw_helper_force_cancel
import com.ditchoom.socket.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.socket.nwhelpers.nw_helper_start
import com.ditchoom.socket.nwhelpers.nw_helper_tls_negotiated_protocol
import com.ditchoom.socket.nwhelpers.nw_helper_tls_negotiated_version
import com.ditchoom.socket.nwhelpers.nw_helper_unsatisfied_reason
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
class NWClientSocketWrapper(
    config: TransportConfig = TransportConfig.Default,
) : NWSocketWrapper(config),
    ClientToServerSocket {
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
        val host = hostname ?: "localhost"
        val ready =
            when (val resolution = config.nameResolution) {
                // Network.framework resolves the name and races the families itself (RFC 8305).
                NameResolution.Platform -> connectTo(host, port, host)
                is NameResolution.Via -> {
                    if (config.tls != null) {
                        throw UnsupportedOperationException(
                            "NameResolution.Via with TLS is not supported on Apple: Network.framework verifies the " +
                                "certificate against the endpoint it is given, and a resolved literal is not the name",
                        )
                    }
                    connectRace(
                        candidates = resolution.candidatesFor(host),
                        pacing = config.connectPacing,
                        verdict = AttemptVerdict::of,
                        close = { nw_helper_force_cancel(it) },
                    ) { candidate -> connectTo(candidate.ip, port, host) }
                }
            }
        config.tls?.let { tls ->
            handshake =
                try {
                    nwHandshake(ready, tls)
                } catch (e: Throwable) {
                    nw_helper_force_cancel(ready)
                    throw e
                }
        }
        this.connection = ready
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

    /**
     * One connect to [endpoint], a name or a literal; [hostname] is what errors name. The ready
     * connection is returned, not adopted; one that failed or was cancelled is cancelled here.
     */
    private suspend fun connectTo(
        endpoint: String,
        port: Int,
        hostname: String,
    ): nw_connection_t {
        val tlsConfig = config.tls
        val useTls = tlsConfig != null
        val verifyCertificates = tlsConfig?.let { it.verifyCertificates && !it.allowSelfSigned } ?: true
        val trace = NwStateTrace("NW TCP connect to $endpoint:$port (tls=$useTls)")
        trace.mark("create begun")
        val conn =
            nw_helper_create_tcp_connection(
                host = endpoint,
                port = port.toUShort(),
                use_tls = NSNumber(bool = useTls),
                verify_certs = NSNumber(bool = verifyCertificates),
                timeout_seconds = config.connectTimeout.inWholeSeconds.toInt(),
                // Honor TcpOption.NoDelay like the JVM/Node/Linux paths do.
                // null (unset) keeps the platform default (Nagle on).
                no_delay = NSNumber(bool = TcpOption.NoDelay in config.io.options),
                alpn = tlsConfig?.applicationProtocols?.map { it.name },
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
        nw_helper_set_state_handler(conn) { state, errorDomain, errorCode, errorDesc, nwEntryNs ->
            trace.connectionState("client", state, errorDomain, errorCode, errorDesc, nwEntryNs.toLong())
        }
        return conn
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
