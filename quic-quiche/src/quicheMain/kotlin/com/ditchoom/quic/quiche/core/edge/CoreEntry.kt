@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicRacedConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.clientJudgeThreads
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.systemTrust
import com.ditchoom.quic.raceEndpoints
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.Dialing
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.admit
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.FirstRoute
import com.ditchoom.transport.network.intoVpn
import com.ditchoom.transport.network.networkMonitor
import com.ditchoom.transport.routeAmong
import com.ditchoom.transport.toward
import com.ditchoom.udp.AnyPeerDatagramChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Loads the quiche binding of this platform, on the setup lane; the lane loads it once and keeps it. */
internal expect fun OnSetupLane.loadCoreQuicheApi(): QuicheApi

/**
 * Connects to [to] on the core, racing its endpoints; a connect whose options cannot be honoured is refused before
 * any name is resolved or socket opened. Each endpoint is one core connect; one that completes after the race
 * was decided is closed at once. [deadline] bounds the whole connect: a name not resolved by then ends it as a TCP connect's does,
 * a [com.ditchoom.transport.TransportException] of the name's failure, and each endpoint has what is left of it.
 */
internal suspend fun connectOnTheCore(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource = radioSourceOfThisRuntime,
    loops: Loops,
    reach: (PeerKey) -> PeerReach = ::reachOf,
): QuicConnect<CoreQuicConnection> {
    when (val verdict = clientVerdictOn(options)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    // Before a name is looked up: a connect that has no network it may use sends nothing, no question for a name either.
    val networks = transport.networks.toward(Dialed.Target(to))
    if (networks != AllowedNetworks.All) {
        val routes = AllowedRoutes(networks, transport.aroundVpnOr(QUIC_AROUND_VPN), Dialed.Target(to), transport.networkMonitor())
        when (radios) {
            // A device that says nothing for the whole connect is answered below as one that does not tell its networks.
            is RadioSource.Pinnable -> {
                val _ = boundedOn(deadline.until) { routes.heard() }
            }
            is RadioSource.None -> Unit
        }
        when (val first = routes.firstOn(radios)) {
            is FirstRoute.None -> return QuicConnect.NoAllowedNetwork(first.failure)
            is FirstRoute.System, is FirstRoute.Of -> Unit
        }
    }
    val candidates =
        transport.endpointsOf(to) { late, lookup ->
            when (val resolved = boundedOn(deadline.until) { lookup() }) {
                is OnClock.Done -> resolved.value
                OnClock.Passed -> late()
            }
        }
    // Nothing of the runtime loads before the options were honoured; the lane's wait is the connect's too.
    val api =
        when (val loaded = quicheApiWithin(deadline)) {
            is LaneAnswer.Done -> loaded.value
            is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
        }
    // One endpoint for the whole race: its candidates' sockets and connections are counted in the same tallies, the caller's when it made them.
    val ledgers = endpointLedgers()
    val raced =
        heldUntilReturned<CoreQuicConnection, QuicRacedConnect<CoreQuicConnection>>({ it.dropped() }) { hold ->
            withContext(ledgers) {
                raceEndpoints(
                    to,
                    candidates,
                    transport,
                    close = { late: CoreQuicConnection -> late.dropped() },
                    attempt = { endpoint ->
                        admitted(endpoint, to, transport, deadline)
                        connectOne(endpoint, to.identity, options, api, deadline, factory, radios, loops, transport, reach)
                    },
                ).also { hold(it.connection) }
            }
        }
    return QuicConnect.Connected(raced.connection, raced.candidateRace)
}

/** Returns once the config's dial check allows [endpoint]; its wait is the connect's, and one that outlasts it sent nothing. */
private suspend fun admitted(
    endpoint: SocketAddress,
    to: Dial,
    transport: TransportConfig,
    deadline: ConnectDeadline,
) {
    if (transport.dialing is Dialing.Unchecked) return
    when (boundedOn(deadline.until) { transport.admit(endpoint, to, DialTransport.Quic) }) {
        is OnClock.Done -> Unit
        OnClock.Passed ->
            raise(
                Raised.ConnEnded(deadline.passedBeforeAnySend(QuicPreSendHold.CheckingAddress)),
                QuicCloseCircumstance.HandshakeFailed,
            )
    }
}

/** One core connect to [endpoint], handed out once its handshake completed; a cancelled attempt leaves nothing open. */
private suspend fun connectOne(
    endpoint: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    api: QuicheApi,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    radios: RadioSource,
    loops: Loops,
    transport: TransportConfig,
    reach: (PeerKey) -> PeerReach,
): CoreQuicConnection {
    val client =
        coreConnect(
            loops = loops,
            radios = radios,
            networks = transport.networks,
            around = transport.aroundVpnOr(QUIC_AROUND_VPN),
            into = transport.intoVpn(),
            host = Host.Literal(endpoint.ip),
            port = endpoint.port.number,
            identity = identity,
            options = options,
            factory = factory,
            api = api,
            deadline = deadline,
            readPolicy = transport.readPolicy,
            writePolicy = transport.writePolicy,
            maxFrameBytes = transport.maxFrameBytes,
            reach = reach,
            network = { transport.networkMonitor() },
        )
    var handed = Handed.No
    try {
        return client.connection.public().also { handed = Handed.Yes }
    } finally {
        when (handed) {
            Handed.Yes -> Unit
            Handed.No -> client.connection.abandon(QuicError.NoError)
        }
    }
}

/**
 * Connects to [peer] over [channel], which the caller lent and keeps, as on a port it shares with ICE and STUN: one
 * attempt, no race. The connection never closes the channel and never moves off it. A connect whose options cannot be
 * honoured is refused before it claims the channel or loads anything; a channel that already carries a QUIC connection or
 * listener is refused ([QuicRefusal.InUse.Channel]).
 */
internal suspend fun connectOverLent(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    deadline: ConnectDeadline,
    factory: BufferFactory,
    loops: Loops,
    transport: TransportConfig = TransportConfig.Default,
): QuicConnect<CoreQuicConnection> {
    // Before the claim and the lane: a connect whose options cannot be honoured touches neither.
    when (val verdict = clientVerdictOn(options)) {
        is OptionVerdict.Refused -> return QuicConnect.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    // The channel is where its owner bound it, which no choice of this connect changes.
    val dialed = Dialed.Endpoint(peer, Dial(identity, peer.port))
    when (val answer = transport.networks.routeAmong(dialed, transport.aroundVpnOr(QUIC_AROUND_VPN)) { NetworksHere.CannotChoose }) {
        is RouteAnswer.Refused -> return QuicConnect.NoAllowedNetwork(answer.failure)
        is RouteAnswer.By -> Unit
    }
    val lent =
        when (val claimed = LentChannels.claim(channel)) {
            is Claimed.Lent -> claimed.channel
            is Claimed.InUse -> return QuicConnect.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val ride = ClientRide.Lent(lent)
        val api =
            when (val loaded = quicheApiWithin(deadline)) {
                is LaneAnswer.Done -> loaded.value
                is LaneAnswer.Late -> return QuicConnect.Failed(publicEndOf(deadline.passedBeforeAnySend(loaded.held)))
            }
        val client =
            coreConnect(
                host = Host.Literal(peer.ip),
                port = peer.port.number,
                identity = identity,
                options = options,
                factory = factory,
                api = api,
                deadline = deadline,
                readPolicy = transport.readPolicy,
                writePolicy = transport.writePolicy,
                loops = loops,
                ride = ride,
                network = { transport.networkMonitor() },
            )
        return QuicConnect.Connected(client.connection.public(), QuicCandidateRace.Unopposed(peer)).also { handed = Handed.Yes }
    } finally {
        // The call owns the io it started, so a call that did not hand the connection over ends after the channel is free:
        // a claim no io took is let go here, and one the io took is the pump's to give back, which this waits for as a close
        // does ([LentClaim.letGo]): the failed or cancelled connection closed its io, so only a thread that is inside the
        // channel is waited for. A channel that is still held at the bound refuses the next connect at once
        // ([QuicRefusal.InUse.Channel]) until that thread left. NonCancellable, so the cleanup is not itself cut short.
        if (handed == Handed.No) {
            lent.claim.entryFailed()
            withContext(NonCancellable) { lent.claim.letGo(transport.clocks).let { } }
        }
    }
}

/**
 * Serves on [channel], which the caller lent and keeps. A channel that already carries a QUIC connection or listener is
 * refused ([QuicRefusal.InUse.Channel]); so is a serve whose options cannot be honoured, by [coreServeLent].
 */
internal suspend fun <C : QuicConnection> serveOverLent(
    serves: Serves<C>,
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    transport: TransportConfig = TransportConfig.Default,
): QuicServe<CoreListener<C>> {
    val lent =
        when (val claimed = LentChannels.claim(channel)) {
            is Claimed.Lent -> claimed.channel
            is Claimed.InUse -> return QuicServe.Refused(QuicRefusal.InUse.Channel)
        }
    var handed = Handed.No
    try {
        val (api, stack) = OnSetupLane.run { quicheApi to netStack }
        val server =
            coreServeLent(
                lent,
                tls,
                serves.of(options),
                factory,
                api,
                transport.readPolicy,
                transport.writePolicy,
                config = ServerConfig(clocks = Clocks.System),
                clock = MonotonicClock,
                stack = stack,
            )
        return QuicServe.Serving(CoreListener(server, serves)).also { handed = Handed.Yes }
    } finally {
        if (handed == Handed.No) lent.claim.entryFailed()
    }
}

/** The quiche binding, loaded on the lane within what is left of [deadline]; it holds nothing to release. */
private suspend fun quicheApiWithin(deadline: ConnectDeadline): LaneAnswer<QuicheApi> =
    OnSetupLane.within(deadline.until, release = {}) { quicheApi }

/** Whether a connected attempt reached its caller. */
private enum class Handed { No, Yes }

/** Serves at [at] on the core; a serve whose options cannot be honoured is refused before any socket opens. */
internal suspend fun <C : QuicConnection> serveOnTheCore(
    serves: Serves<C>,
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    transport: TransportConfig = TransportConfig.Default,
    /** The platform's trust, which a test replaces to judge a client's chain as it says. */
    system: SystemTrust = systemTrust,
    judges: CoroutineDispatcher = clientJudgeThreads,
): QuicServe<CoreListener<C>> {
    // A server's socket is pinned to no radio.
    when (val verdict = serverVerdictOn(serves.of(options), tls, system)) {
        is OptionVerdict.Refused -> return QuicServe.Refused(verdict.refusal)
        is OptionVerdict.Honoured -> Unit
    }
    // The native library and the stack load on the lane, the first time any serve or connect asks for them.
    val (api, bind, stack) =
        OnSetupLane.run { Triple(quicheApi, serveBindOf(at), netStack) }
    val server =
        coreServe(
            bind = bind,
            tls = tls,
            options = serves.of(options),
            factory = factory,
            api = api,
            readPolicy = transport.readPolicy,
            writePolicy = transport.writePolicy,
            config = ServerConfig(clocks = Clocks.System, system = system, judges = judges),
            clock = MonotonicClock,
            stack = stack,
        )
    return QuicServe.Serving(CoreListener(server, serves))
}

/** Ends at once a connection its connect hands to nobody. */
private suspend fun CoreQuicConnection.dropped() {
    val _ = closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Immediate)
}
