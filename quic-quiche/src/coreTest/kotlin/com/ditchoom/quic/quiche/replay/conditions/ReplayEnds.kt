package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.QuicWireConnectionId
import com.ditchoom.quic.ServeWatch
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.RefusedInHandshake
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.checkInHandshake
import com.ditchoom.quic.quiche.core.conn.ClientSession
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.core.conn.SendsAccess
import com.ditchoom.quic.quiche.core.conn.SessionScratch
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.edge.CacheAsk
import com.ditchoom.quic.quiche.core.edge.ClientParts
import com.ditchoom.quic.quiche.core.edge.ClientWiring
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.DatagramSize
import com.ditchoom.quic.quiche.core.edge.EVERY_ROUTE
import com.ditchoom.quic.quiche.core.edge.EdgeMemory
import com.ditchoom.quic.quiche.core.edge.FirstPin
import com.ditchoom.quic.quiche.core.edge.LoopDriver
import com.ditchoom.quic.quiche.core.edge.NetworkSight
import com.ditchoom.quic.quiche.core.edge.OpenedOn
import com.ditchoom.quic.quiche.core.edge.PathCeiling
import com.ditchoom.quic.quiche.core.edge.QUIC_AROUND_VPN
import com.ditchoom.quic.quiche.core.edge.ServerPort
import com.ditchoom.quic.quiche.core.edge.ServerSetup
import com.ditchoom.quic.quiche.core.edge.SocketBound
import com.ditchoom.quic.quiche.core.edge.SocketRoutes
import com.ditchoom.quic.quiche.core.edge.StackSocket
import com.ditchoom.quic.quiche.core.edge.TEST_FLIGHT
import com.ditchoom.quic.quiche.core.edge.addressOf
import com.ditchoom.quic.quiche.core.edge.ceilingOn
import com.ditchoom.quic.quiche.core.edge.clientHandshakeRule
import com.ditchoom.quic.quiche.core.edge.datagramsOn
import com.ditchoom.quic.quiche.core.edge.endpointLedgers
import com.ditchoom.quic.quiche.core.edge.local
import com.ditchoom.quic.quiche.core.edge.offerPlanned
import com.ditchoom.quic.quiche.core.edge.offeredAlpn
import com.ditchoom.quic.quiche.core.edge.openClientLink
import com.ditchoom.quic.quiche.core.edge.orRefuse
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.quic.quiche.core.edge.serverVerdictOn
import com.ditchoom.quic.quiche.core.edge.sessionPlan
import com.ditchoom.quic.quiche.core.edge.sizedBy
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopIds
import com.ditchoom.quic.quiche.core.loop.LoopSend
import com.ditchoom.quic.quiche.core.loop.Readiness
import com.ditchoom.quic.quiche.core.loop.RunningLoop
import com.ditchoom.quic.quiche.core.loop.SpareMade
import com.ditchoom.quic.quiche.core.loop.loopIo
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.loop.startLoop
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.PoolSlot
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.giveCheck
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.testScid
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.TraceMemory
import com.ditchoom.quic.quiche.trace.letGo
import com.ditchoom.quic.quiche.traceRecorderFor
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.Spread
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * [this] link end, which also closes [opened], the real socket the library opened beneath it. The replay carries the
 * datagrams on the link, not on that socket, but the socket is the kernel's and a closed connection or server gives it
 * back: a replay that left it open would take an ephemeral port for the rest of the process.
 */
internal fun EndpointLinks.closingAlso(opened: EndpointLinks): EndpointLinks {
    val link = this
    return object : EndpointLinks by link {
        override fun close(): SocketClosed {
            opened.close()
            return link.close()
        }
    }
}

/**
 * The platform's links, each opened within the call: one that Apple's stack makes in its own time would resume the client on a thread of that
 * stack, and a replay runs on its own thread alone.
 */
@OptIn(InternalDatagramLoopApi::class)
private fun linksOpenedInPlace(stack: NetStack): NativeLinks {
    val real = stack.platformLinks()
    val engine =
        object : DatagramEngine by real.engine {
            override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))
        }
    return NativeLinks(engine, real.probe, real.watch, real.clients)
}

/** The replayed client: the parts a connect builds, on a loop the replay drives on its virtual clock. */
internal class ReplayClient(
    val connection: CoreConnection,
    val parts: ClientParts,
    val loop: Loop,
    val scope: CoroutineScope,
    /** The client socket's address, as the server sees it. */
    val local: PeerKey,
    /** The session ticket the client offered, and whether its first flight waits for 0-RTT. */
    val offer: Offer,
    /** The pool its handlers run on beside the loop's: whoever closes the loop stops it after, as a server's close does. */
    val handlers: PoolSlot,
)

/** Reads and writes wait at most this long: on virtual time, as long as any replay runs. */
internal val REPLAY_DEADLINE = 1.hours

internal fun replayOptions(conditions: Conditions): QuicClientOptions =
    QuicClientOptions.Default
        .withApplicationProtocols(listOf(ALPN))
        .withCertificateCheck(CertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(conditions.idleTimeout) as IdleTimeout.After.Made.Ok).timeout)
        .withHandshakePacing(conditions.handshakePacing)

/**
 * A core server on 127.0.0.1 whose loop the replay drives, over [io]. It is set up on the calling thread, the replay's one, and not on
 * the setup lane a serve uses: its calls on quiche read the replay's clock and draws, and no other thread takes part.
 */
internal suspend fun replayServer(
    api: QuicheApi,
    options: QuicServerOptions,
    factory: BufferFactory,
    io: EndpointLinks,
    clock: VirtualClock,
    tls: QuicTlsConfig = platformTlsConfig(),
    config: ServerConfig,
    /** The ceiling of the server's interface; one it knows makes the server probe for it, as a served address does. */
    ceiling: PathCeiling = PathCeiling.Unknown,
): CoreServer {
    serverVerdictOn(options, tls, config.system).orRefuse()
    // Like the replay's client, no discovery: its probe on a moved path delays the first echo past the walks' bounds.
    // A server given its interface's ceiling probes, as every served address does.
    val size = if (ceiling is PathCeiling.Known) DatagramSize.Probed else DatagramSize.Configured
    val datagrams = options.datagramsOn(size, ceiling)
    return ServerSetup(
        port = ServerPort.Bound(peerKeyOf(LOCALHOST, 0)),
        tls = tls,
        options = options.sizedBy(size).forServer(),
        ceiling = options.ceilingOn(size, ceiling, datagrams),
        datagrams = datagrams,
        factory = factory,
        api = api,
        readPolicy = Deadline.Within(REPLAY_DEADLINE),
        writePolicy = Deadline.Within(REPLAY_DEADLINE),
        config = config,
        wrapIo = { opened -> io.closingAlso(opened) },
        buffers = SocketBuffers.Default,
        clock = clock,
        driver = LoopDriver.Caller,
        stack = testNetStack,
        links = NetStack::platformLinks,
        batching = options.udpBatching,
        mismatch = MismatchResponse.Fail,
        // Callers send in place on every host, as on the replay's client and its one lane: a replay runs the same anywhere.
        sends = SendRule.InPlace,
        starter = ::startLoop,
        observe = currentCoroutineContext()[ServeWatch]?.watch ?: config.observe,
        ledgers = endpointLedgers(),
    ).start()
}

/**
 * A core client of [server]'s port, built as a connect builds one ([ClientParts]), but on a loop with no thread that
 * reads its socket every pass and keeps [clock]'s time, over [io]. Its source connection id is drawn from [seed].
 */
internal suspend fun replayClient(
    api: QuicheApi,
    options: QuicClientOptions,
    factory: BufferFactory,
    io: EndpointLinks,
    clock: VirtualClock,
    /** The replay's time for what the connection waits on and dates: [clock]'s, which the replay wakes. */
    clocks: Clocks,
    serverPort: Int,
    seed: Long,
    link: LinkClass,
    openedOn: OpenedOn = OpenedOn.Unknown,
    standby: StandbySource = StandbySource.None,
    sight: (LoopClock) -> NetworkSight = { NetworkSight.Unobserved },
    /** What the client advertises it receives and probes up to; its buffers hold it. */
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
    /** The address the client has on the replay's link, from the one the host's stack gave its socket. */
    onLink: (PeerKey) -> PeerKey = { it },
    /** How long the client's pauses are: as meant, so that a recording's times can be counted, or as a connection's name says. */
    spread: Spread = AS_MEANT,
    around: AroundVpn = QUIC_AROUND_VPN,
    into: IntoVpn = IntoVpn.WhenBetter,
    routes: SocketRoutes = SocketRoutes.OfTheSystem,
    /** How its first socket was pinned: to a radio's network beside the default one, or to none. */
    pin: SocketPin = SocketPin.Default,
    /** The app's ticket cache, as the connect asked it; none of a test's is asked unless it says so. */
    tickets: CacheAsk = CacheAsk.Nobody,
): ReplayClient {
    val memory = EdgeMemory(factory)
    val datagram =
        when (ceiling) {
            is ReceiveCeiling.OfOptions -> DATAGRAM
            is ReceiveCeiling.OfPath -> maxOf(DATAGRAM, ceiling.payload)
        }
    val limits = BatchLimits(maxDatagrams = BATCH, maxDatagramSize = datagram)
    val loop =
        Loop(
            id = LoopIds.next(),
            name = "condition-replay-client",
            poller = FakePoller(),
            clock = clock,
            receive = ReceiveBatch(memory.native(BATCH * datagram), limits),
            freeOnStop = { },
        )
    val peerKey = peerKeyOf(LOCALHOST, serverPort)
    // A real socket, bound and connected on the host's own stack, so the loop has an address of its own; the replay's io
    // stands in for it, and the link, not the kernel, carries the datagrams.
    val loopIo = testNetStack.loopIo(::linksOpenedInPlace)
    val opened =
        openClientLink(
            loopIo,
            peerKeyOf(LOCALHOST, 0),
            SocketPeer.Connected(peerKey),
            SocketBuffers.Default,
            UdpBatching.PublicCallsOnly,
            FirstPin.Default,
            EVERY_ROUTE,
        )
    val local = onLink(opened.local())
    val socket = StackSocket.Linked(opened.socket, SocketBound(local, opened.bound.granted))
    val config = api.configNew(QUIC_V1)
    encodeAlpnList(offeredAlpn(options), factory).use { api.configSetApplicationProtos(config, addressOf(it), it.remaining()) }
    applyQuicOptions(options, ApiQuicConfigCalls(api, config), ceiling)
    // As a connect does it: without the authorities that the options name no server passes a check of its chain.
    giveCheck(api, config, checkInHandshake(options), factory)
    val handshake = clientHandshakeRule(options, link, Duration.INFINITE)
    handshake.applyTo(api, config)
    val peer = peerKey.encodeToNative(factory)
    val localAddress = local.encodeToNative(factory)
    val name =
        factory.allocate((SERVER_NAME.length + 1).bytes).apply {
            writeText(SERVER_NAME)
            writeByte(0)
            resetForRead()
        }
    val scid = testScid(factory, Random(seed))
    val hex =
        (scid.position() until scid.limit()).joinToString("") {
            scid
                .get(it)
                .toUByte()
                .toString(16)
                .padStart(2, '0')
        }
    val handle =
        api.connect(
            addressOf(name),
            SERVER_NAME.length,
            addressOf(scid),
            QUIC_ISSUED_CONN_ID_LEN,
            localAddress.address,
            localAddress.length,
            peer.address,
            peer.length,
            config,
        )
    // The connection keeps nothing of the config: quiche copied what it needs at connect.
    api.configFree(config)
    name.freeNativeMemory()
    scid.freeNativeMemory()
    val plan = sessionPlan(options, Host(SERVER_NAME), Port(serverPort), supplied = tickets.ticket(), asked = tickets.over)
    val planned = offerPlanned(QuicheConnRef(api, handle), plan, factory)
    val offer = planned.offer
    val scope = CoroutineScope(SupervisorJob())
    val handlers = PoolSlot(HandlerThreads.ByLoopCaller, "condition-replay-handler", HandlerPool.DEFAULT_STALL_BOUND, clock)
    val wiring =
        ClientWiring(
            api,
            handle,
            QuicSessionId("replay"),
            options,
            RefusedInHandshake(checkInHandshake(options), SERVER_NAME),
            memory,
            RunningLoop(
                loop,
                loopIo,
                replayLoopMemory(memory, datagram),
                MemoryHold(Runnable { }),
                WaitResolution(1_000_000L),
                LoopSend(replayBatch(memory, datagram)) { SpareMade.Made(replayBatch(memory, datagram)) },
                CallerLanes.Of(
                    FixedPool(
                        1,
                    ) {
                        CallerSend(
                            it,
                            SendBatch(memory.native(datagram * LANE_DATAGRAMS), BatchLimits(LANE_DATAGRAMS, datagram), lane = 1),
                        )
                    },
                ),
                FixedPool(1) { SessionScratch(it, memory.native(ClientSession.TICKET_BYTES)) },
                handlers,
            ),
            socket,
            { opened -> io.closingAlso(opened) },
            peerKey,
            Deadline.Within(REPLAY_DEADLINE),
            Deadline.Within(REPLAY_DEADLINE),
            scope,
            TEST_FLIGHT,
            handshake,
            SendsAccess.NeverDenied,
            clock,
            Readiness.EveryPass,
            SystemEntropy.shared,
            offer,
            plan.home,
            planned.kept,
            plan.tokens,
            MismatchResponse.Fail,
            clocks = clocks,
            capture = replayCapture(options, memory),
            // The scripted monitor's network changes, and the replay migrates: the path's silence is judged.
            silence = Silence.On,
            spread = spread,
            around = around,
            into = into,
            routes = routes,
            openedOn = openedOn,
            standby = standby,
            sight = sight(clock),
            ledgers = Ledgers(),
            pin = pin,
        )
    val parts = ClientParts(wiring, peer, localAddress)
    val connection =
        parts.connection(
            factory,
            SocketAddress(IpAddress(LOCALHOST), Port(serverPort)),
            QuicConnectionIdentity(QuicSessionId(hex), QuicWireConnectionId.Known(hex)),
        )
    return ReplayClient(connection, parts, loop, scope, local, offer, handlers)
}

/** The trace [options] ask for, let go of with the client's [memory]. */
private fun replayCapture(
    options: QuicClientOptions,
    memory: EdgeMemory,
): TraceCapture =
    when (val made = traceRecorderFor(options, Clocks.System)) {
        is TraceMemory.Made.Refused -> refuse(made.refusal)
        is TraceMemory.Made.Ok -> made.value.also { memory.alsoReleases(it::letGo) }
    }

/** The copy slots and flight arena of a replay client's loop, freed with the client's memory. */
private fun replayBatch(
    memory: EdgeMemory,
    datagram: Int,
): SendBatch = SendBatch(memory.native(datagram * BATCH_DATAGRAMS), BatchLimits(BATCH_DATAGRAMS, datagram))

private const val BATCH_DATAGRAMS = 64
private const val LANE_DATAGRAMS = 8

private fun replayLoopMemory(
    memory: EdgeMemory,
    datagram: Int,
): LoopMemory =
    LoopMemory(
        List(LoopMemory.COPY_SLOTS) { memory.native(datagram) },
        List(LoopMemory.DRAIN_SLOTS) { memory.native(LoopMemory.DRAIN_BYTES) },
        FlightArena(memory.native(LoopMemory.ARENA_BYTES)),
    ) { memory.factory().nativeBytes(datagram) }.also { shared -> memory.alsoReleases(shared::close) }

/** The host every replayed socket binds: the link, not the kernel, carries the datagrams. */
internal const val LOCALHOST = "127.0.0.1"
private val ALPN = ApplicationProtocol("test")
private const val SERVER_NAME = "localhost"
private const val QUIC_V1 = 1
private const val BATCH = 64
private const val DATAGRAM = 1500
