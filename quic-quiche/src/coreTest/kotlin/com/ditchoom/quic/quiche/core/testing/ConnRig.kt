package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.Span
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.conn.ChainSource
import com.ditchoom.quic.quiche.core.conn.ClientSession
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnAddress
import com.ditchoom.quic.quiche.core.conn.ConnLedger
import com.ditchoom.quic.quiche.core.conn.ConnMemory
import com.ditchoom.quic.quiche.core.conn.ConnSide
import com.ditchoom.quic.quiche.core.conn.ConnSink
import com.ditchoom.quic.quiche.core.conn.ConnectReport
import com.ditchoom.quic.quiche.core.conn.EarlyPlan
import com.ditchoom.quic.quiche.core.conn.EarlyReport
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.FlightSize
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.conn.HeldReads
import com.ditchoom.quic.quiche.core.conn.KeptTicket
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.core.conn.Paths
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.conn.SessionScratch
import com.ditchoom.quic.quiche.core.conn.SlotRules
import com.ditchoom.quic.quiche.core.conn.TokenHome
import com.ditchoom.quic.quiche.core.conn.buildConn
import com.ditchoom.quic.quiche.core.conn.freeInfo
import com.ditchoom.quic.quiche.core.conn.sendsAccess
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopSend
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SharedBatch
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.loop.SocketRefs
import com.ditchoom.quic.quiche.core.loop.SpareMade
import com.ditchoom.quic.quiche.core.loop.rehome
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.path.ClientPaths
import com.ditchoom.quic.quiche.core.path.IdIssuer
import com.ditchoom.quic.quiche.core.path.NetworkWatch
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.path.SinglePath
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.sansio.SystemEntropy
import kotlinx.coroutines.Runnable

/** What a connection told its sink. */
internal class RecordingSink : ConnSink {
    val established = ArrayList<ConnectReport>()
    val incoming = ArrayList<Long>()
    val ended = ArrayList<ConnEnd>()
    val outcomes = ArrayList<CloseOutcome>()

    /** Whether the handshake had completed, as each end said. */
    val fates = ArrayList<HandshakeFate>()

    /** How many times the connection said its memory was freed. */
    var releases = 0
        private set

    override fun released(qlog: Qlog) {
        releases++
    }

    override fun established(report: ConnectReport) {
        established += report
    }

    override fun earlyData(report: EarlyReport) = Unit

    override fun incoming(
        stream: QuicStreamId,
        arrival: Arrival,
    ) {
        incoming += stream.id
    }

    override fun ticket(
        bytes: NativeBytes,
        length: Int,
    ) = Unit

    override fun ended(
        end: ConnEnd,
        held: HeldReads,
        outcome: CloseOutcome,
        handshake: HandshakeFate,
    ) {
        ended += end
        outcomes += outcome
        fates += handshake
    }
}

/** A loop of its own over [poller] and [clock], with no thread: tests call [Loop.pass]. It receives into memory of [rig]. */
internal fun loopOver(
    poller: Poller,
    clock: LoopClock,
    maxDatagrams: Int = 64,
    time: QuicheTime = QuicheTime.Own,
    rig: RigMemory = RigMemory(),
): Loop =
    Loop(
        id = 1,
        name = "test-loop",
        poller = poller,
        clock = clock,
        receive =
            ReceiveBatch(
                rig.native(maxDatagrams * 1500),
                BatchLimits(maxDatagrams = maxDatagrams, maxDatagramSize = 1500),
            ),
        freeOnStop = { },
        time = time,
    )

/** A loop's shared memory for a test: [copies] copy slots made with it, more made on use, and an arena of [arenaBytes], all of [rig]. */
internal fun testLoopMemory(
    copies: Int = 4,
    arenaBytes: Int = 64 * 1024,
    rig: RigMemory = RigMemory(),
    more: () -> MadeMemory = { MadeMemory.Made(nativeBytes(1500)) },
): LoopMemory =
    LoopMemory(
        List(copies) { rig.native(1500) },
        List(LoopMemory.DRAIN_SLOTS) { rig.native(LoopMemory.DRAIN_BYTES) },
        FlightArena(rig.native(arenaBytes)),
        more,
    )

/** What a loop's client connections copy a session ticket through: the loop's, shared by all of them, as in production. */
internal fun testSessions(rig: RigMemory = RigMemory()): FixedPool<SessionScratch> =
    FixedPool(1) { SessionScratch(it, rig.native(ClientSession.TICKET_BYTES)) }

/** A connection built the way a connect builds one, on [loop], sending through [socket]. */
internal fun testConn(
    api: QuicheApi,
    rules: SlotRules,
    target: SendTarget,
    capture: TraceCapture,
    loop: Loop,
    socket: SendPort,
    clock: LoopClock,
    sink: ConnSink,
    counts: ConnCounts,
    access: AccessGuard = AccessGuard.Unguarded,
    peer: PeerKey = PeerKey.v4(443, 0x7F000001L),
    memory: ConnMemory = ConnMemory(testLoopMemory(), leakedMemory(), nativeBytes(255)),
    silence: SilenceRule = QUIET_RULE,
    ask: (SocketAsk) -> Unit = NO_MOVES,
    sessions: FixedPool<SessionScratch> = testSessions(),
): Conn =
    buildConn(
        rules = rules,
        qlog = Qlog.None,
        q = QuicheConnRef(api, QuicheConn(1L)),
        side =
            ConnSide.Client(
                SystemEntropy.shared,
                Offer.NoTicket,
                sessions,
                KeptTicket.None,
                TokenHome.NotKept,
                ask,
                access.sendsAccess(peer),
                ChainSource.NotAsked,
                silence,
                EarlyPlan.None,
                ServerCheckedBy.Nobody,
            ),
        address =
            ConnAddress(
                SockAddr(0L, 0),
                SockAddr(0L, 0),
                peer,
                PeerKey.v4(50_000, 0x7F000001L),
                target,
                SocketTicket.FIRST,
            ),
        memory = memory,
        flight = FlightSize(records = 512),
        capture = capture,
        port = loop.port,
        socket = socket,
        clock = clock,
        time = loop.time,
        sink = sink,
        loopEntrant = Entrant.loopTurn(loop.id, 1),
        counts = counts,
        ledger = ConnLedger(),
    )

/** The rules every core test rig builds its connections with: the production defaults, except that a pacing clock mismatch fails. */
internal val CoreTestRules: SlotRules =
    SlotRules.forWaits(
        WaitResolution(1_000_000L),
        SlotRules.Default.handshake,
        SlotRules.Default.close,
        mismatch = MismatchResponse.Fail,
    )

/**
 * One connection built the way a connect builds one, over a scripted quiche, a fake socket and a virtual clock, on a
 * loop with no thread. [pass] runs one loop pass at the clock's time.
 */
internal class ConnRig(
    val api: QuicheApi = StubQuicheApi(),
    rules: SlotRules = CoreTestRules,
    val io: EndpointLinks = FakeIo(),
    target: SendTarget = SendTarget.ConnectedPeer,
    private val maxDatagrams: Int = 64,
    capture: TraceCapture = TraceCapture.Off,
    val clock: VirtualClock = VirtualClock(),
    poller: Poller = FakePoller(),
    time: QuicheTime = QuicheTime.Own,
    access: AccessGuard = AccessGuard.Unguarded,
    peer: PeerKey = PeerKey.v4(443, 0x7F000001L),
    lanes: CallerLanes = CallerLanes.None,
    /** What the rig makes for itself: freed when its connection is, at the end of the test. */
    private val own: RigMemory = RigMemory(),
    memory: ConnMemory = ConnMemory(testLoopMemory(rig = own), leakedMemory(), own.native(255)),
    silence: SilenceRule = QUIET_RULE,
    /** What the connection asks of its sockets; dropped unless a test watches. */
    ask: (SocketAsk) -> Unit = NO_MOVES,
    ownership: SocketOwnership = SocketOwnership.Owned,
    /** What the endpoint runs once it left the loop, where a connect hands the connection to its release. */
    onLeft: Runnable = Runnable { },
) {
    val sink = RecordingSink()
    val counts = ConnCounts()
    val loop = loopOver(poller, clock, maxDatagrams, time, own)
    val socket = SendPort(io, loop.port, lanes, RecordingWork(), loop.counts, loop.callerCounts)
    private val sessions = testSessions(own)
    val conn: Conn =
        testConn(api, rules, target, capture, loop, socket, clock, sink, counts, access, peer, memory, silence, ask, sessions)

    /** Which socket the loop says carries. */
    val carried = unreadCarried()
    private var networks = 0L
    val endpoint =
        Endpoint(
            SocketRefs(notPolledRef()) { notPolledRef() },
            io,
            socket,
            Route.Fixed(
                conn,
                SharedBatch(LoopSend(batch()) { SpareMade.Made(batch()) }),
                carried,
                unwatchedRest(loop),
            ),
            onLeft,
            ownership = ownership,
        )

    /** A batch of the loop's, the first or a spare: a client collects into those its loop shares, as in production. */
    private fun batch() = SendBatch(own.native(maxDatagrams * 1500), BatchLimits(maxDatagrams, 1500))

    /** The address of the socket the loop says carries is on a network none was on before: asked of the loop. */
    fun rehome() = loop.rehome(endpoint, carried.read().ticket, NetworkId.Link(NetworkKind.Cellular, ++networks))

    init {
        loop.attach(endpoint)
        conn.start()
        // The connection takes pooled runs (its path scratch, a close's linger copy) that its release gives back: the test ends it.
        FixtureGiveBack.register { conn.release(Runnable { own.free() }) }
    }

    /** One pass at [at] nanoseconds. */
    fun pass(at: Long = clock.at.value): NextDue {
        clock.at = Nanos(at)
        return loop.pass(Nanos(at))
    }
}

/** The poller reports every socket the endpoint has beside its carrying one; a token none of them has changes nothing. */
internal fun ConnRig.besideReadable() {
    for (token in 0 until 8) if (token != endpoint.token) endpoint.readable(token)
}

/** A client's paths over [q], as a connect builds them, with every address zero. */
internal fun stubClientPaths(
    q: QuicheConnRef,
    target: SendTarget = SendTarget.ConnectedPeer,
    rigMemory: BufferFactory = leakedMemory(),
): Paths =
    Paths.Client(
        ClientPaths(
            q,
            SinglePath(q, SockAddr(0L, 0), SockAddr(0L, 0), target),
            rigMemory,
            IdIssuer(rigMemory, testDriverActions()),
            SystemEntropy.shared,
            { info, made -> q.freeInfo(info, made) },
            NO_MOVES,
            QUIET_RULE,
            NetworkWatch(Nanos(0L), IdleTimeout.Never),
        ),
    )

/** A rig's path silence is not judged; its awaiting-peer probe backs off to quiche's default 30 s idle timeout. */
internal val QUIET_RULE: SilenceRule
    get() = SilenceRule(Silence.Off, Span(30_000_000_000L), PathNewsCell(), AS_MEANT)

/** A rig's sockets never move: what its connection asks of them is dropped. */
private val NO_MOVES: (SocketAsk) -> Unit = { }
