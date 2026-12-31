package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.within
import com.ditchoom.tcp.nwhelpers.ConnectionSecurityPlain
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.tcp.nwhelpers.nw_helper_create_tcp_connection
import com.ditchoom.tcp.nwhelpers.nw_helper_set_state_handler
import com.ditchoom.tcp.nwhelpers.nw_helper_start
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_protocol
import com.ditchoom.tcp.nwhelpers.nw_helper_tls_negotiated_version
import com.ditchoom.tcp.nwhelpers.nw_helper_unsatisfied_reason
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.Dialing
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.asThisDeviceSays
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.lookedUpAsThisDeviceSays
import com.ditchoom.transport.notPut
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.currentCoroutineContext
import platform.Foundation.NSData
import platform.Foundation.NSNumber
import platform.Network.nw_connection_t
import kotlin.time.Duration

/**
 * Client socket implementation using Apple's Network.framework.
 *
 * Supports both plain TCP and TLS connections with zero-copy data transfer.
 * TLS is derived from [TcpConfig.tls] in [open].
 */
@OptIn(ExperimentalForeignApi::class, InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
internal class NWTcpConnection internal constructor(
    config: TcpConfig,
    private val binding: NetworkBinding,
    /** What stands for the system's roots: they themselves, or a test's own. */
    private val systemRoots: TrustAnchors,
    private val security: AsksSecurity = AsksSecurity.Itself,
) : NWSocketWrapper(config),
    TcpClientConnection {
    constructor(config: TcpConfig, binding: NetworkBinding) : this(config, binding, TrustAnchors.System)

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: Tls = Tls.None
        private set

    override val tls: Tls get() = handshake

    // C API nw_connection_state_t values:
    // 0=invalid/setup, 1=waiting, 2=preparing, 3=ready, 4=failed, 5=cancelled
    override suspend fun open(to: Dial) {
        config.tls?.let { requireBuilt(it.certificateCheck) }
        val identity =
            when (val presented = config.tls?.clientIdentity) {
                is ClientIdentityUse.Presents -> identityWithin(config.connectTimeout, presented.identity, to)
                ClientIdentityUse.None, null -> null
            }
        claim.dialing(letGo = { withRelease { it.abort() } }) {
            val ready =
                try {
                    asThisDeviceSays { connectAll(to, identity) }
                } catch (e: Throwable) {
                    // A close or an abort during the connect cancelled its attempt: that is the close's doing, not a failed connect.
                    if (closedLocally && e !is kotlinx.coroutines.CancellationException) throw closedWhileOpening(SocketOperation.Connect)
                    throw e
                }
            config.tls?.let { tls ->
                handshake =
                    try {
                        nwHandshake(ready.conn, tls).also { shookHands(PeerProof.atHandshakeEnd(it.version, tls.certificateCheck)) }
                    } catch (e: Throwable) {
                        ready.release.abort()
                        throw e
                    }
            }
            adopt(ready.conn, ready.release)
            // Given once it is adopted: a close after this step finds it, and one before it found nothing to end.
            if (claim.give(ready.release) == SocketClaim.Given.TooLate) {
                ready.release.abort()
                throw closedWhileOpening(SocketOperation.Connect)
            }
        }
        claim.handedOver(SocketOperation.Connect)
        this.connectionReady = true
    }

    /** The system has the connect timeout for it, before the dial has its own, as a name's lookup does. */
    private suspend fun identityWithin(
        limit: Duration,
        identity: TlsIdentity,
        to: Dial,
    ): Any =
        config.clocks.monotonic.within(limit, {
            throw TransportException(TransportFailure.Timeout.Connect(limit, Dialed.Target(to), LocalStall.Unsupported))
        }) { identity.toNwIdentity(security) }

    private suspend fun connectAll(
        to: Dial,
        identity: Any?,
    ): ReadyConnection =
        when (config.nameResolution) {
            // Network.framework resolves the name and races the families itself (RFC 8305): endpoints given are dialed as they are.
            // It does not say which address it is about to dial, so with a check to ask the name is resolved here.
            NameResolution.Platform ->
                when (config.transport.dialing) {
                    is Dialing.Checked -> raceEndpoints(config.transport.endpointsOf(to), to, identity)
                    Dialing.Unchecked ->
                        when (to) {
                            is Dial.HostPort ->
                                lookedUpAsThisDeviceSays {
                                    tellOffChoice(to.host)
                                    connectTo(to.host.nwText(), to.port.number, to.identity, Dialed.Target(to), identity)
                                }
                            is Dial.Endpoints -> raceEndpoints(to.all, to, identity)
                        }
                }
            // TLS sends the name, not the literal, and checks the certificate against it.
            is NameResolution.Via -> raceEndpoints(config.transport.endpointsOf(to), to, identity)
        }

    /** Network.framework looks the name up itself, and does not say over which network. */
    private suspend fun tellOffChoice(host: Host) {
        if (host !is Host.Name || binding === NetworkBinding.DefaultRoute) return
        currentCoroutineContext()[ConnectRecorder]?.lookedUpOffChoice(host.ascii, config.transport.networks)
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
        ) { candidate ->
            config.transport.admitWithin(candidate, to, DialTransport.Stream)
            connectTo(candidate.ip.toString(), candidate.port.number, to.identity, Dialed.Endpoint(candidate, to), identity)
        }

    /**
     * The server's `no_application_protocol` alert (RFC 7301 §3.2), or null for another failure. Security reports
     * that alert only as the generic errSSLFatalAlert, which it also gives missing_extension, ech_required and any unlisted number: with an
     * offer out, a refused offer is the likely one, and it is an answer about the one dial, never a verdict.
     */
    private fun alpnRefusal(
        errorDomain: Int,
        errorCode: Int,
        said: ChainCheck,
    ): TransportException? {
        val offered = config.tls?.applicationProtocols.orEmpty()
        return if (said !is ChainCheck.Refusal &&
            errorDomain == SocketErrorTypeTls &&
            errorCode == ERR_SSL_FATAL_ALERT &&
            offered.isNotEmpty()
        ) {
            TransportException(TransportFailure.Tls.NoApplicationProtocol(offered))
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
        val requiredType =
            when (val on = requiredOf(binding)) {
                is OnInterfaces.OfType -> on.type
                is OnInterfaces.Refused -> throw notPut(dialed, on.why)
            }
        val trace = NwStateTrace("NW TCP connect to $endpoint:$port (tls=$useTls)")
        trace.mark("create begun")
        // Without TLS nobody asks the judge; the strictest check stands there, never the absence of one.
        val check = tlsConfig?.certificateCheck ?: CertificateCheck.Required.Default
        val sessions = SessionsOf.of(check)
        val anchors = if (check is CertificateCheck.Required) TrustAnchors.of(check.roots, systemRoots) else systemRoots
        val judge = ServerJudge(check, anchors, identityHost.certificateHost, config.clocks.wall)
        val conn =
            nw_helper_create_tcp_connection(
                host = endpoint,
                port = port.toUShort(),
                // The host as a certificate names it: an address without its brackets and zone (the SSL policy's host must parse as
                // one, or it is matched as a DNS name and an IP SAN never covers it), a name in A-labels without its root dot.
                server_name = identityHost.certificateHost,
                security = if (useTls) connectionSecurity(check) else ConnectionSecurityPlain,
                anchor_certificates =
                    when (anchors) {
                        TrustAnchors.System -> null
                        is TrustAnchors.Only -> anchors.certificates
                        is TrustAnchors.BesideTheSystems -> anchors.certificates
                    },
                system_too = anchors is TrustAnchors.BesideTheSystems,
                keeps_sessions = sessions == SessionsOf.EqualChecks,
                // 0: Network.framework gets no limit of its own. Ours bounds the whole establishment below; a second limit handed to
                // NW races it, and when NW's wins the dial ends as an OS ETIMEDOUT, not as the Timeout.Connect the caller set (and a
                // limit under a second would round to 0 anyway).
                timeout_seconds = 0,
                // KeepAlive, as the JVM/Node/Linux paths apply it (no-delay is always on); a listener's accepted connections take the same.
                keep_alive = NSNumber(bool = config.options.keepAlive),
                alpn = tlsConfig?.applicationProtocols?.map { it.name },
                identity = identity,
                min_minor = clientMinimumTlsVersion.minor,
                required_interface_type = requiredType,
                judge = {
                    status,
                    sent,
                    path,
                    verdict,
                    ->
                    judge.judge(status, certificatesOf(sent), certificatesOf(path)) { verdict!!(it) }
                },
            ) ?: throw TransportException(IoFault.ConnectionNotCreated)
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
            // Network.framework is given no connection timeout (timeout_seconds = 0 in create_tcp_parameters), so the whole
            // establishment, TCP and TLS together, is bounded here, by one limit: the same bound the JVM and Linux connects put
            // on their TLS handshake. NW's own would cover the TCP handshake only, and race this one.
            config.clocks.monotonic.within(config.connectTimeout, {
                trace.mark("connect timeout (${config.connectTimeout}) elapsed")
                throw TransportException(
                    TransportFailure.Timeout.Connect(config.connectTimeout, dialed, LocalStall.Unsupported),
                )
            }) {
                states.awaitReady(
                    refusal = { errorDomain, errorCode, errorDesc ->
                        when (val withheld = withheldAccess(nw_helper_unsatisfied_reason(conn))) {
                            WithheldAccess.None ->
                                alpnRefusal(errorDomain, errorCode, judge.said)
                                    ?: mapSocketException(errorDomain, errorDesc, WhileDialing.To(dialed), errorCode, judge.said)
                            is WithheldAccess.Known -> withheld.connectFailure(dialed)
                        }
                    },
                    start = { nw_helper_start(conn) },
                )
            }
            // A check whose sessions nobody keeps is asked on every connection: a handshake that ended without the question proved nothing.
            if (useTls && sessions == SessionsOf.Nobody && judge.said === ChainCheck.NotRun) {
                throw TransportException(ServerJudge.NO_CERTIFICATE.why)
            }
        } catch (e: Throwable) {
            attempted(attempt)
            release.abort()
            // A failed connect carries its NW timeline; a cancellation is the caller's, not ours to annotate.
            if (e !is kotlinx.coroutines.CancellationException) e.addSuppressed(NwStateTimeline(trace.render()))
            throw e
        } finally {
            judge.recess()
        }
        attempted(attempt)
        return ReadyConnection(conn, release)
    }
}

/** The interfaces a connection may use, as Network.framework takes them. */
private sealed interface OnInterfaces {
    /** Those of `nw_interface_type_t` [type]; [ANY_INTERFACE] for all. */
    class OfType(
        val type: Int,
    ) : OnInterfaces

    class Refused(
        val why: NetworkRefusal,
    ) : OnInterfaces
}

/** `nw_interface_type_other`, which no choice asks for: here it stands for no requirement. */
private const val ANY_INTERFACE = 0

private fun requiredOf(binding: NetworkBinding): OnInterfaces =
    when (binding) {
        NetworkBinding.DefaultRoute -> OnInterfaces.OfType(ANY_INTERFACE)
        is NetworkBinding.To ->
            when (val pin = binding.pin) {
                is NetworkPin.Kind ->
                    OnInterfaces.OfType(
                        when (pin.kind) {
                            InterfaceKind.Wifi -> 1
                            InterfaceKind.Cellular -> 2
                            InterfaceKind.Wired -> 3
                        },
                    )
                is NetworkPin.Interface, is NetworkPin.Handle -> OnInterfaces.Refused(NetworkRefusal.CannotChoose)
            }
    }

/** Security's errSSLFatalAlert (SecBase.h): the peer sent a fatal alert Security has no code of its own for. */
private const val ERR_SSL_FATAL_ALERT = -9802

@OptIn(kotlinx.cinterop.UnsafeNumber::class)
private fun certificatesOf(ders: List<*>?): List<NSData> = ders.orEmpty().map { it as NSData }

/** The text NW dials for this host: a name as a resolver is asked for it, or a literal's address with its zone. */
private fun Host.nwText(): String =
    when (this) {
        is Host.Name -> lookup
        is Host.Literal -> address.toString()
    }
