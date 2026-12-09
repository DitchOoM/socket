@file:OptIn(com.ditchoom.socket.quic.InternalQuicApi::class, com.ditchoom.socket.udp.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.use
import com.ditchoom.network.networkId
import com.ditchoom.socket.quic.LocalEndpointSupport
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicConnectionIdentity
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicWireConnectionId
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.connectionId
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.ClientTokens
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.conn.NetworkChange
import com.ditchoom.socket.quic.core.conn.sendsAccess
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.loop.Loops
import com.ditchoom.socket.quic.core.loop.Placement
import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.quic.core.sched.HandlerChoice
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.encodeToNative
import com.ditchoom.socket.quic.hostSockAddrLayout
import com.ditchoom.socket.quic.keyLogDirectory
import com.ditchoom.socket.quic.nameTrafficSecretsLog
import com.ditchoom.socket.quic.session.QuicSessionId
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.quic.tuning.UdpBatching
import com.ditchoom.socket.quic.wireClientConnectivityTap
import com.ditchoom.socket.udp.SocketAddressCodec
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * Everything [coreConnect] does that opens a socket, a file or a native library, on the [setupLane]: what it made is
 * released here if a step fails or it is cancelled, and is the unstarted client's once it returns.
 */
internal suspend fun OnSetupLane.connectOnLane(
    capture: TraceCapture,
    radioWait: RadioWait,
    ask: RouteAsk,
    host: String,
    peerHost: String,
    port: Int,
    serverName: String,
    options: QuicOptions,
    datagramSize: DatagramSize,
    factory: BufferFactory,
    api: QuicheApi,
    deadline: ConnectDeadline,
    readPolicy: ReadPolicy,
    writePolicy: WritePolicy,
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo,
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
    maxFrameBytes: Int,
): UnstartedClient {
    val memory = EdgeMemory(factory)
    var setup: ClientSetup = ClientSetup.Unstarted(memory)
    try {
        val keyLogDirectory = keyLogDirectory()
        val peer = UdpSocket.resolve(peerHost, port)
        val peerKey = peer.toPathKey()
        val codec = SocketAddressCodec(hostSockAddrLayout)
        val route = UdpSocketChannelFactory(peer, codec, factory, factory, MAX_DATAGRAM, LocalEndpointSupport.Bindable)
        // The loops' buffers hold what the path to the peer may carry, read before the socket is open: a loopback peer's
        // interface, or the largest that leaves the host. The socket's own interface then bounds the connection.
        val set = loopsFor(loops, options.datagramsOn(datagramSize, mtus.estimateFor(peerKey)))
        val running =
            when (val placed = set.place(factory, api)) {
                is Placement.Placed -> placed.running
                is Placement.SetClosed -> raise(Raised.LoopsClosed(LoopEnd.Closed), QuicCloseCircumstance.HandshakeFailed)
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
        val pin = firstPinOf(options.migration, radios, memory, radioWait)
        val monitor = ask.monitor
        val first = FirstSocketAsk(host, port, peer, peerKey, route, { routes.routeFor(peerKey, it, ask) }, deadline)
        val socket = openClientSocket(ride, first, pin, running, memory, buffers, batching, access, factory)
        val opened = ClientSetup.Opened(seated, socket)
        setup = opened
        val local = socket.local()
        val ceiling = options.ceilingOn(datagramSize, mtus.clientCeiling(local, peerKey), set.datagrams)
        val sight = sightOf(pin, monitor, running.loop.clock)
        val openedOn = pin.networkOr(monitor.state.value.networkId)
        val handshake = clientHandshakeRule(options, linkClassOf(openedOn), deadline.remaining())
        val peerSockAddr = codec.encodeToNative(peer, factory)
        setup = ClientSetup.PeerEncoded(opened, peerSockAddr)
        val localSockAddr = local.encodeToNative(factory)
        val encoded = ClientSetup.Encoded(opened, peerSockAddr, localSockAddr)
        setup = encoded
        val (scidHex, handle) =
            SystemEntropy.shared.connectionId(factory).use { scid ->
                hex(scid) to
                    nullTerminated(serverName, factory).use { name ->
                        withClientConfig(api, options, handshake, ceiling, factory) { shared ->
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
                        handlers = handlers,
                        maxFrameBytes = maxFrameBytes,
                    ),
                    peerSockAddr,
                    localSockAddr,
                )
            }
        setup = ClientSetup.Built(built)
        val identity = QuicConnectionIdentity(QuicSessionId(scidHex), QuicWireConnectionId.Known(scidHex))
        val connection = built.connection(factory, peer, identity)
        wireClientConnectivityTap(options, built.capture, connection, monitor)
        api.nameTrafficSecretsLog(handle, built.capture, QuicRole.Client, keyLogDirectory) { QuicSessionId(scidHex) }
        val started =
            StartedClient(
                CoreClient(connection, built.conn, running.loop, socket.report(local.port), built),
                offer,
                ServerCheck(connection, built.conn, built.chain),
            )
        // The connection holds all of it, unstarted: the hand delivers it to the caller, who starts it, or releases it here
        // if the caller left. A pinned connection stays on its radio's network whatever the default route does: no feed
        // moves it, and the loss of that network ends it.
        setup = ClientSetup.Established
        return UnstartedClient(started, built) {
            when (pin) {
                is FirstPin.Default -> {
                    scope.watchForEnd(monitor, sight)
                    ride.followsNetwork {
                        scope.feedNetwork(monitor, ClientFeed(connection, built), { ask.probe(route) }, onMoveOf(options.migration))
                    }
                }
                is FirstPin.Radio -> scope.watchRadio(pin, sight) { connection.network(NetworkChange.PinnedLost) }
            }
        }
    } finally {
        setup.endFailed()
    }
}
