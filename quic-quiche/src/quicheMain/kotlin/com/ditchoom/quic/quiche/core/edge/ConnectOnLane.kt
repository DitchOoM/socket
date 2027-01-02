@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toHexString
import com.ditchoom.buffer.use
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.networkId
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicWireConnectionId
import com.ditchoom.quic.quiche.LocalEndpointSupport
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.RefusedInHandshake
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.checkInHandshake
import com.ditchoom.quic.quiche.connectionId
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.ClientTokens
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.sendsAccess
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.loop.Placement
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.Hurry
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.hasNamedZone
import com.ditchoom.quic.quiche.hostSockAddrLayout
import com.ditchoom.quic.quiche.keyLogDirectory
import com.ditchoom.quic.quiche.nameTrafficSecretsLog
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.another
import com.ditchoom.quic.quiche.trace.letGo
import com.ditchoom.quic.quiche.wireClientConnectivityTap
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.standbySourceOfThisDevice
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.encodeToNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * Everything [coreConnect] does that opens a socket, a file or a native library, on the [setupLane]: what it made is
 * released here if a step fails or it is cancelled, and is the unstarted client's once it returns.
 */
internal suspend fun OnSetupLane.connectOnLane(
    /** The connect's part in its capture; the connection takes one of its own, let go of with its memory. */
    connects: TraceCapture,
    radioWait: RadioWait,
    ask: RouteAsk,
    peerIp: IpAddress,
    port: Int,
    identity: Host,
    options: QuicClientOptions,
    credentials: ClientIdentityLoan,
    /** The app's ticket cache, asked as the connect began. */
    tickets: CacheAsk,
    /** Which networks the connection may use. */
    networks: AllowedNetworks,
    /** Whether it may go around a VPN. */
    around: AroundVpn,
    /** When it moves into a VPN that came up beside it. */
    into: IntoVpn,
    datagramSize: DatagramSize,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: Deadline,
    writePolicy: Deadline,
    wrapIo: (EndpointLinks) -> EndpointLinks,
    loops: Loops,
    buffers: SocketBuffers,
    flight: FlightSize,
    batching: UdpBatching,
    ride: ClientRide,
    tokens: ClientTokens,
    mismatch: MismatchResponse,
    access: AccessGuard,
    radios: RadioSource,
    handlers: HandlerChoice,
    maxFrameBytes: ByteCount,
    /** Who the connection tells its facts to, and the name they carry: the observed connect's, read where its context is. */
    observe: Watch,
    link: Where.Link,
    ledgers: Ledgers,
    hurry: Hurry,
    /** Whether the peer is this host. */
    reach: (PeerKey) -> PeerReach,
): UnstartedClient {
    val memory = EdgeMemory(factory)
    val opening = factory.whileOpening()
    val capture = connects.another().also { held -> memory.alsoReleases(held::letGo) }
    var setup: ClientSetup = ClientSetup.Unstarted(memory)
    try {
        val keyLogDirectory = keyLogDirectory()
        val serverName = identity.certificateHost
        val peer =
            UdpSocket.resolve(Host.Literal(peerIp), Port(port)).getOrElse {
                raise(Raised.ConnEnded(ConnEnd.NoUsablePath), QuicCloseCircumstance.HandshakeFailed)
            }
        // The zone names an interface this host does not have: no path leads there, and without the zone it would be another address.
        if (peer.ip.hasNamedZone()) raise(Raised.ConnEnded(ConnEnd.NoUsablePath), QuicCloseCircumstance.HandshakeFailed)
        val peerKey = peer.toPeerKey()
        val codec = SocketAddressCodec(hostSockAddrLayout)
        val route = UdpSocketChannelFactory(peer, codec, factory, factory, MAX_DATAGRAM, LocalEndpointSupport.Bindable)
        // The loops' buffers hold what the path to the peer may carry, read before the socket is open: a loopback peer's
        // interface, or the largest that leaves the host. The socket's own interface then bounds the connection.
        val set = loopsFor(loops, options.datagramsOn(datagramSize, mtus.estimateFor(peerKey)))
        val running =
            when (val placed = set.place(factory, api)) {
                is Placement.Placed -> placed.running
                is Placement.SetClosed -> raise(Raised.LoopsClosed(LoopEnd.Closed), QuicCloseCircumstance.HandshakeFailed)
                is Placement.NotJdkMemory ->
                    raise(
                        Raised.FactoryNotNative(factory.allocate(1.bytes)),
                        QuicCloseCircumstance.HandshakeFailed,
                    )
                is Placement.MemoryRefused -> memoryRefused(placed.thrown.throwable)
                is Placement.PollerRefused ->
                    raise(
                        Raised.SocketRefused(NativeSocketRefusal(placed.refusal)),
                        QuicCloseCircumstance.HandshakeFailed,
                    )
                is Placement.ThreadRefused -> loopThreadRefused(placed.thrown.throwable)
            }
        val seated = ClientSetup.Seated(memory, running.loop)
        setup = seated
        // No network carries what stays on this host, and a lent channel is where its owner bound it: its connect was refused if it may use only some.
        val may =
            if (ride is ClientRide.Lent ||
                ride is ClientRide.Given ||
                reach(peerKey) == PeerReach.ThisHost
            ) {
                AllowedNetworks.All
            } else {
                networks
            }
        val allowed = AllowedRoutes(may, around, Dialed.Endpoint(peer, Dial(identity, Port(port))), ask.monitor)
        allowed.readCards()
        val pin = firstPinOf(allowed, radios, memory, radioWait)
        // The device as this connection may use it: what a network it may not use does is no news to it.
        val monitor = allowed.monitor
        val first = FirstSocketAsk(peer, peerKey, route, { routes.routeFor(peerKey, it, ask) }, deadline)
        val before = monitor.heardSoFar()
        val socket = openClientSocket(ride, first, pin, running, memory, buffers, batching, access, factory, allowed)
        val opened = ClientSetup.Opened(seated, socket)
        setup = opened
        val local = socket.local()
        val after = monitor.heardSoFar()
        val on = openedOn(reach(peerKey), pin, before, after, local)
        val ceiling = options.ceilingOn(datagramSize, mtus.clientCeiling(local, peerKey), set.datagrams)
        val sight = sightOf(pin, monitor, running.loop.clock)
        val handshake =
            clientHandshakeRule(options, linkClassOf(pin.networkOr(after.reading.state.networkId)), deadline.remaining())
        val peerSockAddr = codec.encodeToNative(peer, opening)
        setup = ClientSetup.PeerEncoded(opened, peerSockAddr)
        val localSockAddr = local.encodeToNative(opening)
        val encoded = ClientSetup.Encoded(opened, peerSockAddr, localSockAddr)
        setup = encoded
        val supplied = tickets.ticket()
        val (scidHex, handle) =
            SystemEntropy.shared.connectionId(opening).use { scid ->
                scid.toHexString() to
                    nullTerminated(serverName, opening).use { name ->
                        withClientConfig(api, options, handshake, ceiling, opening, credentials) { shared ->
                            api.connect(
                                addressOf(name),
                                serverName.length,
                                addressOf(scid),
                                QUIC_ISSUED_CONN_ID_LEN,
                                localSockAddr.address,
                                localSockAddr.length,
                                peerSockAddr.address,
                                peerSockAddr.length,
                                shared.config,
                            )
                        }
                    }
            }
        val quiche = QuicheConnRef(api, handle)
        setup = ClientSetup.Connected(encoded, quiche)
        val plan = sessionPlan(options, identity, Port(port), tokens, credentials, supplied, tickets.over, tickets.told)
        val planned = offerPlanned(quiche, plan, factory)
        val offer = planned.offer
        val scope = CoroutineScope(SupervisorJob())
        // Until the connection is built nothing can be sent: a step that fails before then hands the ticket back. From then on
        // the connection's own end hands it back, if it never sent.
        val built =
            planned.kept.backIfThrows {
                ClientParts(
                    ClientWiring(
                        api,
                        handle,
                        QuicSessionId(scidHex),
                        options,
                        RefusedInHandshake(checkInHandshake(options), serverName),
                        memory,
                        running,
                        socket,
                        wrapIo,
                        peerKey,
                        readPolicy,
                        writePolicy,
                        scope,
                        flight,
                        handshake,
                        access.sendsAccess(peerKey),
                        clock = running.loop.clock,
                        readiness = socket.readiness(),
                        offer = offer,
                        tickets = plan.home,
                        kept = planned.kept,
                        tokens = plan.tokens,
                        mismatch = mismatch,
                        clocks = deadline.clocks,
                        capture = capture,
                        silence = ride.silenceOn(options.migration, monitor),
                        openedOn = on,
                        standby = allowed.standby(standbySourceOfThisDevice),
                        pin = pin.socketPin(),
                        around = around,
                        into = into,
                        routes = SocketRoutes.Of(allowed),
                        sight = sight,
                        handlers = handlers,
                        maxFrameBytes = maxFrameBytes,
                        observe = observe,
                        link = link,
                        ledgers = ledgers,
                        hurry = hurry,
                    ),
                    peerSockAddr,
                    localSockAddr,
                )
            }
        setup = ClientSetup.Built(built)
        val identity = QuicConnectionIdentity(QuicSessionId(scidHex), QuicWireConnectionId.Known(scidHex))
        val connection = built.connection(factory, peer, identity)
        wireClientConnectivityTap(options, built.capture, connection, ask.monitor)
        api.nameTrafficSecretsLog(handle, built.capture, QuicRole.Client, keyLogDirectory) { QuicSessionId(scidHex) }
        val started =
            StartedClient(
                CoreClient(connection, built.conn, running.loop, socket.report(local.port), built),
                offer,
                ServerCheck(connection, built.conn, built.chain),
            )
        // The connection holds all of it, unstarted: the hand delivers it to the caller, who starts it, or releases it here
        // if the caller left. A pinned connection stays on its radio whatever the default route does: its feed knows of nothing else, and a
        // report that the radio's network is lost is a hint that has it probe, not an end.
        setup = ClientSetup.Established
        return UnstartedClient(started, built) {
            when (pin) {
                is FirstPin.Default -> {
                    scope.watchForEnd(monitor, sight)
                    ride.followsNetwork {
                        scope.feedClient(
                            on,
                            monitor,
                            ClientFeed(connection, built),
                            // The feed runs on the lane, so it is there already: it waits for no setup it did not wait for.
                            { question ->
                                OnSetupLane.run { routes.routeFor(peerKey, route, RouteAsk(ask.monitor, ask.probe, question.asked)) }
                            },
                            onMoveOf(options.migration),
                            opened = before,
                            timer = FeedTimer.OnClock(running.loop.clock),
                        )
                    }
                }
                is FirstPin.Radio ->
                    scope.followRadio(
                        pin,
                        allowed,
                        sight,
                        onMoveOf(options.migration),
                        ClientFeed(connection, built),
                        stands = built::stands,
                        tell = connection::network,
                    )
            }
        }
    } finally {
        setup.endFailed()
    }
}
