@file:OptIn(com.ditchoom.socket.quic.InternalQuicApi::class, com.ditchoom.buffer.flow.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.use
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.LocalEndpointSupport
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicConnectionIdentity
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicSessionId
import com.ditchoom.socket.quic.QuicWireConnectionId
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpBatching
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.clientAlpnOffer
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.ClientTokens
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.conn.NetworkChange
import com.ditchoom.socket.quic.core.conn.accessGuardOfThisPlatform
import com.ditchoom.socket.quic.core.conn.sendsAccess
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.core.loop.Placement
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.encodeToNative
import com.ditchoom.socket.quic.generateScid
import com.ditchoom.socket.quic.hostSockAddrLayout
import com.ditchoom.socket.quic.keyLogDirectory
import com.ditchoom.socket.quic.nameTrafficSecretsLog
import com.ditchoom.socket.quic.resolveNetworkMonitor
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.quic.traceRecorderFor
import com.ditchoom.socket.quic.wireClientConnectivityTap
import com.ditchoom.socket.udp.SocketAddressCodec
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Connects to [host]:[port] (an address literal) on the run-to-completion core and returns once the handshake
 * completed and the server passed [verifyServer]. Setup that opens files, sockets and native libraries runs on the [setupLane], off the caller's thread, so a
 * caller on a main dispatcher is never blocked; the handshake wait parks on the caller's own context. The connection
 * owns its socket, bound to the address the route to the peer leaves from, and shares a loop thread, the one of [loops]
 * with the fewest connections; the socket ends with the connection.
 * [wrapIo] may wrap the socket's batch interface, which a test uses to see which thread sends and receives;
 * [routeSource] answers where the route to the peer leaves from, which a test uses to move it.
 */
internal suspend fun coreConnect(
    host: String,
    port: Int,
    serverName: String,
    options: QuicOptions,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: ReadPolicy,
    writePolicy: WritePolicy,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
    loops: Loops = Loops.Shared,
    buffers: SocketBuffers = SocketBuffers.Default,
    flight: FlightSize = CLIENT_FLIGHT,
    routeSource: suspend (UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() },
    batching: UdpBatching = options.udpBatching,
    ride: ClientRide = clientRideOfThisPlatform,
    datagramSize: DatagramSize = DatagramSize.Probed,
    tokens: ClientTokens = ClientTokens.NotKept,
    mismatch: MismatchResponse = MismatchResponse.Unpaced,
    access: AccessGuard = accessGuardOfThisPlatform,
    radios: RadioSource = radioSourceOfThisRuntime,
): CoreClient {
    // Before the setup lane, a socket or a file: a connect whose option values cannot be honoured opens nothing.
    verdictOn(options, radios = radios).orRefuse()
    ride.pinVerdict(options.migration).orRefuse()
    // A session whose protocol the options do not list fails here too, before a route is asked for.
    clientAlpnOffer(options)
    val peerHost = peerHostFor(host)
    val sized = ride.optionsFor(options.sizedBy(datagramSize))
    // The wait for the lane is the connect's too: a deadline that passes while the lane is busy ends the connect, and the
    // lane releases a setup that finishes after it.
    val started =
        when (
            val answer =
                OnSetupLane.within(deadline.remaining(), StartedClient::abandon) {
                    connectOnLane(
                        host,
                        peerHost,
                        port,
                        serverName,
                        sized,
                        factory,
                        api,
                        deadline,
                        readPolicy,
                        writePolicy,
                        wrapIo,
                        loops,
                        buffers,
                        flight,
                        routeSource,
                        batching,
                        ride,
                        tokens,
                        mismatch,
                        access,
                        radios,
                    )
                }
        ) {
            is LaneAnswer.Done -> answer.value
            is LaneAnswer.Late -> raise(Raised.ConnEnded(deadline.passedBeforeAnySend()), QuicCloseCircumstance.HandshakeFailed)
        }
    var setup: ClientSetup = ClientSetup.Started(started)
    try {
        return started.established(serverName, sized, deadline.budget()).also { setup = ClientSetup.Established }
    } finally {
        setup.endFailed()
    }
}

/**
 * Everything [coreConnect] does that opens a socket, a file or a native library, on the [setupLane]: what it made is
 * released here if a step fails or it is cancelled, and is the started client's once it returns.
 */
private suspend fun OnSetupLane.connectOnLane(
    host: String,
    peerHost: String,
    port: Int,
    serverName: String,
    options: QuicOptions,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: ReadPolicy,
    writePolicy: WritePolicy,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo,
    loops: Loops,
    buffers: SocketBuffers,
    flight: FlightSize,
    routeSource: suspend (UdpSocketChannelFactory) -> RouteSource,
    batching: UdpBatching,
    ride: ClientRide,
    tokens: ClientTokens,
    mismatch: MismatchResponse,
    access: AccessGuard,
    radios: RadioSource,
): StartedClient {
    val memory = EdgeMemory(factory)
    var setup: ClientSetup = ClientSetup.Unstarted(memory)
    try {
        // The application's trace factory runs here, on the setup lane and not on the caller's thread, and before anything opens.
        val capture = traceRecorderFor(options)
        val keyLogDirectory = keyLogDirectory()
        val peer = UdpSocket.resolve(peerHost, port)
        val peerKey = peer.toPathKey()
        val codec = SocketAddressCodec(hostSockAddrLayout)
        val route = UdpSocketChannelFactory(peer, codec, factory, factory, MAX_DATAGRAM, LocalEndpointSupport.Bindable)
        val running =
            when (val placed = loopsFor(loops).place(factory, api)) {
                is Placement.Placed -> placed.running
                is Placement.SetClosed -> raise(Raised.LoopsClosed, QuicCloseCircumstance.HandshakeFailed)
                is Placement.NotJdkMemory -> raise(Raised.FactoryNotNative(factory.allocate(1)), QuicCloseCircumstance.HandshakeFailed)
                is Placement.PollerRefused ->
                    raise(
                        Raised.SocketRefused(NativeSocketRefusal(placed.refusal)),
                        QuicCloseCircumstance.HandshakeFailed,
                    )
                is Placement.ThreadRefused -> loopThreadRefused(placed.thrown.throwable)
            }
        val seated = ClientSetup.Seated(memory, running.loop)
        setup = seated
        val pin = firstPinOf(options.migration, radios, deadline.remaining(), memory)
        val ask = FirstSocketAsk(host, port, peer, peerKey, route, routeSource, deadline)
        val socket = openClientSocket(ride, ask, pin, running, memory, buffers, batching, access, factory)
        val opened = ClientSetup.Opened(seated, socket)
        setup = opened
        val local = socket.local()
        val monitor = resolveNetworkMonitor(options.networkMonitor)
        val sight = sightOf(pin, monitor, running.loop.clock)
        val openedOn = pin.networkOr(monitor.state.value.networkId)
        val handshake = clientHandshakeRule(options, linkClassOf(openedOn), deadline.remaining())
        val peerSockAddr = codec.encodeToNative(peer, factory)
        setup = ClientSetup.PeerEncoded(opened, peerSockAddr)
        val localSockAddr = local.encodeToNative(factory)
        val encoded = ClientSetup.Encoded(opened, peerSockAddr, localSockAddr)
        setup = encoded
        val (scidHex, handle) =
            generateScid(factory).use { scid ->
                hex(scid) to
                    nullTerminated(serverName, factory).use { name ->
                        withClientConfig(api, options, handshake, factory) { shared ->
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
        val plan = sessionPlan(options, serverName, port, tokens)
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
                        capture = capture,
                        silence = ride.silenceOn(options.migration, monitor),
                        openedOn = openedOn,
                        standby = standbySourceOfThisRuntime,
                        pin = pin.socketPin(),
                        sight = sight,
                    ),
                    peerSockAddr,
                    localSockAddr,
                )
            }
        setup = ClientSetup.Built(built)
        val connection = built.connection(factory, peer, QuicConnectionIdentity(QuicSessionId(scidHex), QuicWireConnectionId.Known(scidHex)))
        wireClientConnectivityTap(options, built.capture, connection, monitor)
        api.nameTrafficSecretsLog(handle, built.capture, QuicRole.Client, keyLogDirectory) { QuicSessionId(scidHex) }
        val started =
            StartedClient(
                CoreClient(connection, built.conn, running.loop, socket.report(local.port), built),
                offer,
                ServerCheck(connection, built.conn, built.chain),
            )
        // Placing the endpoint hands the memory to the loop, whose release of the connection frees it, whatever happens next.
        setup = ClientSetup.Started(started)
        built.start()
        // A pinned connection stays on its radio's network whatever the default route does: no feed moves it, and the loss of
        // that network ends it.
        when (pin) {
            is FirstPin.Default -> {
                scope.watchForEnd(monitor, sight)
                ride.followsNetwork {
                    scope.feedNetwork(monitor, ClientFeed(connection, built), { routeSource(route) }, onMoveOf(options.migration))
                }
            }
            is FirstPin.Radio -> scope.watchRadio(pin, sight) { connection.network(NetworkChange.PinnedLost) }
        }
        // The connection is started and holds all of it: the hand delivers it to the caller, or ends it if the caller left.
        setup = ClientSetup.Established
        return started
    } finally {
        setup.endFailed()
    }
}

/** The most datagrams one batch of a client socket carries. */
internal const val CLIENT_BATCH = 64
internal const val MAX_DATAGRAM = 1500

/** A client connection's flight recording unless the connect asks for another size: enough for a walk's handshakes. */
internal val CLIENT_FLIGHT = FlightSize(records = 2048)
