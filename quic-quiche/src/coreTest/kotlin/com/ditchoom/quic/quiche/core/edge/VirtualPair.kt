package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.truncated
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SleepPlan
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.clearThreadVirtualTime
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopLife
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.put
import com.ditchoom.quic.quiche.core.testing.refusedRead
import com.ditchoom.quic.quiche.core.testing.testBindFailure
import com.ditchoom.quic.quiche.core.testing.testIoFailure
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Besides
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.currentThreadId
import com.ditchoom.quic.quiche.replay.conditions.LOCALHOST
import com.ditchoom.quic.quiche.replay.conditions.ReplayClient
import com.ditchoom.quic.quiche.replay.conditions.replayClient
import com.ditchoom.quic.quiche.replay.conditions.replayServer
import com.ditchoom.quic.quiche.setThreadVirtualTimeNanos
import com.ditchoom.quic.quiche.tape.OverlapCheckQuicheApi
import com.ditchoom.quic.quiche.tape.TapeBook
import com.ditchoom.quic.quiche.tape.TapeSeat
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.Spread
import com.ditchoom.transport.network.StandbySource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How a [VirtualPair] client's second socket reads: as a socket does, failing once after a read, or dead. */
internal enum class SecondReads { Normally, FailAfterARead, Dead }

/** The network a pair's test names for a move it asks for. */
internal val MOVE_NETWORK: NetworkId = NetworkId.Link(NetworkKind.Wifi, 1L)

/** The network a pair's test names for a rehome: another one than [MOVE_NETWORK]. */
internal val REHOME_NETWORK: NetworkId = NetworkId.Link(NetworkKind.Cellular, 2L)

/** The pair's client is told its socket's address is on [network] now, for the socket the loop says carries. */
internal fun VirtualPair.rehome(network: NetworkId = REHOME_NETWORK) =
    client.parts.rehome(
        client.parts.carried
            .read()
            .ticket,
        network,
    )

/**
 * A translator begins between the ends and does not know the way back, as the io test kit's `VirtualDatagramNet.translateOneWay`: from now
 * on what the client sends from the address it has arrives from [appearsAs], and what the server sends there is lost with nobody told.
 * What the server still sends to the client's own address arrives.
 */
internal fun VirtualPair.translateOneWay(appearsAs: PeerKey) {
    val real = clientAddress()
    val before = natSees
    natSees = { key -> before(key).let { if (it == real) appearsAs else it } }
    unbound += appearsAs
}

/** Which end of a [VirtualPair]. */
internal enum class End { Client, Server }

/** Which datagrams toward the client the link delivers. */
internal enum class Delivery {
    /** Every one, wherever the server addressed it. */
    ToEnd,

    /** Only those addressed to the port the client's socket is bound to when they arrive, as real sockets do. */
    ToAddress,
}

/** When a [VirtualPair]'s body runs: once both ends established, or as soon as the client started its handshake. */
internal enum class PairStart { Established, Started }

/** One datagram an end handed its socket, at virtual [at] nanoseconds from the pair's start. */
internal class Sent(
    val from: End,
    val at: Long,
    val bytes: ByteArray,
)

/**
 * A real core client and a real core server on one thread and one virtual clock, quiche's own clock included, joined by
 * a link that delays every datagram by [oneWay] each way and loses none; a test may change [oneWay], and datagrams sent
 * after take the new delay. Tests drive time with [runUntil] and [runFor]; coroutines they launch on the pair's scope
 * run between passes.
 *
 * What runs next at one virtual time is [TurnOrder]'s to say and nothing else's: both ends are set up, passed and called on the test's
 * thread, and a pair another thread stepped into fails. A test that needs a race names the order that makes it; one that needs real
 * threads uses a served and connected core ([serveCore], [connectCore]), or Lincheck.
 */
internal class VirtualPair private constructor(
    oneWay: Duration,
    private val api: QuicheApi,
    private val delivery: Delivery,
    linkSeed: Long,
    /** Where the pair's io, clock and turns are told: the tape of its api. */
    private val seat: TapeSeat,
    private val turns: SimTurns,
    base: ClockBase,
) {
    val clock = VirtualClock(Nanos(ORIGIN), base = base)

    /**
     * The network between the ends: delay, jitter, loss, reordering, duplication, MTU and NAT rebinding, on this pair's
     * virtual clock. A test sets what it wants of the link before or during a run; the pair's other knobs are about its
     * sockets, not the network.
     */
    val link = FakeDatagramLink({ clock.at.value }, linkSeed).also { it.oneWay = oneWay }

    /** The delay each datagram takes each way; a test may change it, and datagrams sent after take the new delay. */
    var oneWay: Duration
        get() = link.oneWay
        set(value) {
            link.oneWay = value
        }
    private val waiting = mapOf(End.Client to ArrayDeque<Arrived>(), End.Server to ArrayDeque())

    /** A datagram that reached an end: from the client's port [port] at the server, to it at the client; sent from [from]. */
    private class Arrived(
        val bytes: ByteArray,
        val port: Int,
        val from: PeerKey,
    )

    /** Every datagram either end sent, in order, the lost ones included. */
    val sent = ArrayList<Sent>()

    /** One datagram at the server's socket: from [address] when it arrived, or to [address] when the server sent it. */
    class Hop(
        val at: Long,
        val address: PeerKey,
        val bytes: ByteArray,
    ) {
        val size: Int get() = bytes.size
    }

    /** What reached the server's socket, by the address the link says it came from. */
    val receivedAtServer = ArrayList<Hop>()

    /** What the server sent toward a peer address, whether or not the network had a binding for it. */
    val repliedTo = ArrayList<Hop>()

    /** Client addresses the network holds no binding for: what the server sends there is lost, as at a NAT's unmapped port. */
    val unbound = HashSet<PeerKey>()

    /**
     * What a peer that means to break the protocol does to a datagram [End] sends, before the link carries it: the bytes
     * the other end reads. Null leaves every datagram as sent. [sent] keeps what the end wrote, not what the link carried.
     */
    var forge: ((End, ByteArray) -> ByteArray)? = null

    /** The largest datagram the link carries, its MTU less the headers; a larger one is sent and lost, as DF makes it. */
    var carries: Int
        get() = link.mtu
        set(value) {
            link.mtu = value
        }

    /** The link loses the next [count] datagrams [end] sends. */
    fun lose(
        end: End,
        count: Int,
    ) {
        link.dropNext(end, count)
    }

    /** The link holds what [end] sends from now on until [release]. */
    fun hold(end: End) = link.hold(end)

    /** What [end] sent while held arrives now, at the other end's sockets, before the next pass reads them. */
    fun deliverHeldNow(end: End) = deliverNow(link.takeHeld(end))

    /** What [end] sent while held is taken off the link, which carries what [end] sends from now on, for [deliverNow] to bring later. */
    fun takeHeldDatagrams(end: End): List<FakeDatagramLink.Wired> = link.takeHeld(end)

    /** These datagrams arrive now, at the end each was sent toward, before the next pass reads them: late, from the source they carry. */
    fun deliverNow(datagrams: List<FakeDatagramLink.Wired>) {
        for (datagram in datagrams) {
            when (val port = deliveredTo(datagram)) {
                null -> Unit
                else -> {
                    if (datagram.to == End.Server) receivedAtServer += Hop(now(), datagram.source, datagram.bytes)
                    waiting.getValue(datagram.to).addLast(Arrived(datagram.bytes, port, datagram.source))
                }
            }
        }
    }

    /** What [end] sent while held leaves now, in order, and arrives together: one receive batch at the other end. */
    fun release(end: End) = link.release(end)

    /** What [end] sent while held leaves now, last sent first, and arrives together: one receive batch read in the opposite order. */
    fun releaseReversed(end: End) = link.releaseReversed(end)

    /** The first datagram [end] sent while held arrives alone, as a receive batch of its own; the rest stay held. */
    fun releaseFirst(end: End) = link.releaseFirst(end)

    /** How many datagrams the link holds from [end]. */
    fun heldFrom(end: End): Int = link.heldFrom(end)

    /** Datagrams the client's quiche was handed, counted at the client's api. */
    var clientRecvs = 0
        private set

    /** The ports the client's next moves bind to, in order, as an OS may hand back a port the socket left. */
    val movePorts = ArrayDeque<Int>()

    /** Whether the client's next sockets fail to open, as a bind to an address the host does not hold. */
    var refuseOpens = false

    /** Whether the client's next sockets are made without waiting and then fail, as a Network.framework one can. */
    var opensArriveThenFail = false

    /** Whether the client's next sockets are made without waiting and never get ready, as a Network.framework one awaiting a path. */
    var opensStayInTheMaking = false

    /** Whether the client's carrying socket has no room: every send on it waits. */
    var clientSocketFull = false

    /** Whether the client's second socket has no room: what it is given is lost, the carrying one's go on. */
    var secondSocketFull = false

    /**
     * The share, 0.0 to 1.0, of the datagrams on the default route (a port not pinned to a network) that either end sends
     * and the network loses, drawn from a fixed seed: a Wi-Fi that answers, badly. A socket pinned to another network is not
     * touched.
     */
    var defaultLoss = 0.0
    private val lossDraws = kotlin.random.Random(LOSS_SEED)

    /** How long the client's next sockets take to open, made without waiting: as a Network.framework one, seconds on a poor network. */
    var opensTake: Duration = Duration.ZERO

    /** The second socket being made and when it is, while [opensTake] says it takes time. */
    private class Making(
        val at: Long,
        val open: () -> Beside,
    )

    private var making: Making? = null

    /** When each of them was asked, in virtual nanoseconds from the pair's start. */
    val openedAt = ArrayList<Long>()

    /** How many second sockets the client's loop asked its io for. */
    var opensAsked = 0
        private set

    /** Where each of them was asked to bind. */
    val bindsAsked = ArrayList<PeerKey>()

    /** What an open of a second socket is refused with, one after another, before any opens again ([refuseOpens] refuses alike for ever). */
    val openAnswers = ArrayDeque<Beside>()

    /** The client sockets that failed for good, by the error every later call on them gives. */
    private val dead = HashMap<SocketTicket, DatagramRefusal>()

    /** The socket that carries the client fails for good with [error], as the system says it once the socket's network is gone. */
    fun carryingDies(error: DatagramRefusal) {
        dead[carrying] = error
    }

    /** The socket whose reads throw, and whether it said first that it holds datagrams back. */
    private class Throwing(
        val ticket: SocketTicket,
    ) {
        var saidBacklog = false
    }

    private var throwing: Throwing? = null

    /** Each read of the socket that carries the client throws from now on, after one that says more datagrams wait inside the io. */
    fun carryingReadsThrow() {
        throwing = Throwing(carrying)
    }

    /** The second socket the client has open fails for good with [error]. */
    fun secondDies(error: DatagramRefusal) {
        dead[secondTicket()] = error
    }

    /** The ticket of the client's second socket, while the loop holds one. */
    fun secondTicket(): SocketTicket = second?.ticket ?: throw AssertionError("no second socket")

    /** The addresses the client's next second sockets bind to, as on another interface; its own address when empty. */
    val moveHosts = ArrayDeque<PeerKey>()

    private var moveNetworks = 0L

    /** A network no move of this pair named before: a move toward it is a new ask, never one an open move serves. */
    fun freshNetwork(): NetworkId = NetworkId.Link(NetworkKind.Wifi, 100L + ++moveNetworks)

    /** How the client's second socket reads. */
    var secondReads = SecondReads.Normally

    /** Client ports the link carries nothing from or to, as a network that took the address and routes none of it. */
    val deadClientPorts = HashSet<Int>()

    /** The client's second socket, while its loop holds one beside the carrying one. */
    private class Second(
        val key: PeerKey,
        val ticket: SocketTicket,
    )

    private var second: Second? = null

    /** The socket a landed move left, while the client's loop drains it. */
    private var left: Second? = null

    /** Whether the socket the last promotion left is still written: its path stays open. */
    private var leftWrites = LeftWrites.Never

    /** The datagrams the client sent from the socket of a path kept beside the one that carries, by their sizes. */
    val sentBeside = ArrayList<Int>()

    /** Datagrams the client read on the socket a landed move left. */
    var leftReads = 0

    /**
     * Whether every datagram addressed to the left socket is lost on arrival, as if it came after the socket was closed:
     * what the server sent toward the old address is never read. Datagrams for the socket while it still carries are
     * delivered; only the port the landing leaves is deaf.
     */
    var leftDeaf = false

    /**
     * Whether every datagram addressed to the left socket is kept on the link instead, until [releaseLeft]: what the
     * server sent toward the old address arrives late, by a clock the test does not set but a signal it gives.
     */
    var holdLeft = false

    private val heldLeft = ArrayList<Arrived>()

    /** [count] junk datagrams the connection drops join those kept for the left socket: more than a pass reads. */
    fun keepJunkForLeft(count: Int) {
        val port = checkNotNull(leftPort()) { "no left socket" }
        repeat(count) { heldLeft += Arrived(ByteArray(20), port, serverKey) }
    }

    /** How many datagrams are kept for the left socket now. */
    fun heldForLeft(): Int = heldLeft.size

    /** The datagrams kept for the left socket reach its receive buffer now, unread, and are no longer kept. */
    fun releaseLeft() {
        holdLeft = false
        waiting.getValue(End.Client).addAll(heldLeft)
        heldLeft.clear()
    }

    /**
     * Whether the left socket always has more to give: every read fills the batch with a datagram the connection
     * ignores, as a sender refilling the buffer as fast as it is read would.
     */
    var floodLeft = false

    /** How many datagrams the flood of [floodLeft] gave the client. */
    var leftFlooded = 0
        private set

    /** What the left socket's next read fails with, once: the error an io reports for it, whether or not it is final. */
    var leftFault: DatagramRefusal? = null

    /** How many datagrams were lost because the left socket was [leftDeaf]. */
    var lostToDeafLeft = 0
        private set

    /** Datagrams the client tagged for the socket a landed move left: its io sends none of them. */
    var leftTagged = 0
        private set

    /** How many left sockets the client's loop closed. */
    var leftsClosed = 0
        private set

    /** When the client's loop last promoted a second socket, in virtual nanoseconds from the pair's start. */
    var promotedAt = -1L
        private set

    /** How many second sockets the client's loop promoted. */
    var promotions = 0
        private set

    /** Packets the client's quiche counted on its paths that are not active, read at the last promotion. */
    var idleRecvAtPromotion = -1L
        private set

    /** Packets the client's quiche counted on its paths that are not active: after a landing, the left one's. */
    fun clientIdlePathsRecv(): Long {
        var recv = 0L
        for (index in 0L until MOST_PATHS) {
            val stats = api.connPathStats(clientConn, index) ?: continue
            if (!stats.active) recv += stats.recv
        }
        return recv
    }

    /** The port of the socket a landed move left, while the client holds it. */
    fun leftPort(): Int? = left?.key?.port

    private var carrying = SocketTicket.FIRST

    /** How many sockets the client holds now, and the most it ever held at once. */
    var clientSockets = 1
        private set
    var mostClientSockets = 1
        private set

    /** Datagrams the client tagged for a socket it does not hold: the connection's view and the loop's disagreed. */
    var strayDatagrams = 0
        private set

    /** Whether the client's sockets on the default route carry nothing, as a dark Wi-Fi link: pinned ones still carry. */
    var defaultDark = false

    /** Whether what the client sends on the default route is lost while what comes there arrives: a network that works one way. */
    var defaultMute = false

    /** Client addresses, their ports 0, whose sockets carry nothing: the interface of a network that is up and dead. */
    val darkHosts = HashSet<PeerKey>()

    /** Networks, each by the client's address on it with port 0, that carry nothing either way, or lose only what the client sends. */
    val darkNetworks = HashSet<PeerKey>()
    val muteNetworks = HashSet<PeerKey>()

    /** The network each client port the server sees is on. */
    private val networkOfPort = HashMap<Int, PeerKey>()

    /** The size of each datagram the client sent from a socket on the default route that carried nothing. */
    val lostOnDefault = ArrayList<Int>()

    /** What the default route's path takes longer than the link each way, as a slow Wi-Fi beside a fast standby link. */
    var defaultSlower: Duration = Duration.ZERO

    /** The same of what the client sends from one address, whatever its port. */
    val slowerHosts = HashMap<PeerKey, Duration>()

    /** Whether the client's sockets pinned to a network carry nothing either, as a standby link that answers nothing. */
    var pinnedDark = false

    /** The address the server sees a client socket's datagrams come from: a NAT that rebinds changes it. */
    var natSees: (PeerKey) -> PeerKey = { it }

    /** How many passes the pair's loops made, both ends: a bound on a long run's work. */
    var passes = 0L
        private set

    /** Whether the client's io refuses to pin a socket, as the native stack does. */
    var refusePins = false

    /** The address a pinned second socket binds to, as the standby link's interface: the pair's own until a test names one. */
    var pinnedHost: PeerKey = PeerKey.v4(0, 0x7F000003L)

    /** The address an unpinned second socket binds to when a test names one: the default route's interface. */
    var unpinnedHost: PeerKey? = null

    /** Where an unpinned second socket asked to bind to an address leaves from, told the port it gets; none where the bind is refused. Null leaves it to [unpinnedHost]. */
    var boundAt: ((PeerKey, Int) -> PeerKey?)? = null

    /** The pin of each second socket the client's loop asked for, in order. */
    val pins = ArrayList<SocketPin>()

    /** The client ports opened pinned to a network: they carry while the default route is dark. */
    private val pinnedPorts = HashSet<Int>()

    /** The network feed's clock and waits on the pair's virtual time, which the pair's runs wake. */
    val feedTimer = PairTimer { clock.at }

    /** How many second sockets the client's loop closed without promoting them. */
    var secondsClosed = 0
        private set

    /** The client's quiche handle, seen with its first datagram. */
    private var clientConn = QuicheConn(1L)

    /** Destination connection ids the client's quiche holds for paths it has not used. */
    fun clientSpareIds(): Long = api.connAvailableDcids(clientConn)

    /** The client's first path as quiche reports it: its PMTU, congestion window and packets counted lost. */
    fun clientFirstPath(): com.ditchoom.quic.quiche.QuicPathStats = api.connPathStats(clientConn, 0) ?: error("the client has no path")

    /** Every path the client's quiche holds, in its own order, as it reports them now. */
    fun clientPaths(): List<com.ditchoom.quic.quiche.QuicPathStats> {
        val paths = ArrayList<com.ditchoom.quic.quiche.QuicPathStats>()
        var index = 0L
        while (index < MOST_PATHS) {
            paths += api.connPathStats(clientConn, index) ?: break
            index++
        }
        return paths
    }

    /** Whether the client's quiche connection has heard the peer's close. Not to be asked once the core's connection ended: it is freed then. */
    fun clientQuicheDrains(): Boolean = api.connIsDraining(clientConn)

    /** The client's quiche starts a key update (RFC 9001 section 6), as the application's own call would; whether it took. */
    fun clientInitiatesKeyUpdate(): Boolean = api.connInitiateKeyUpdate(clientConn)

    /** How many key updates the client's quiche has made or taken. */
    fun clientKeyUpdates(): Long = api.connKeyUpdates(clientConn)

    /** How many more bidirectional streams the server lets the client open. */
    fun clientStreamsLeft(): Long = api.connPeerStreamsLeftBidi(clientConn)

    fun clientScidsLeft(): Long = api.connScidsLeft(clientConn)

    /** The address the server sees the client's datagrams come from now. */
    fun clientAddress(): PeerKey = natSees(clientKey)

    /** The port the client's socket is bound to now. */
    fun clientPort(): Int = clientKey.port

    lateinit var server: CoreServer
        private set
    lateinit var client: ReplayClient
        private set
    private lateinit var serverKey: PeerKey
    private lateinit var clientKey: PeerKey
    private var nextPort = 0

    /** Virtual nanoseconds since the pair started. */
    fun now(): Long = clock.at.value - ORIGIN

    /** The datagrams [end] sent at or after [from] nanoseconds. */
    fun sentBy(
        end: End,
        from: Long = 0L,
    ): List<Sent> = sent.filter { it.from == end && it.at >= from }

    /** What [runUntil] does with a coroutine that is still ready when both loops have settled. */
    enum class ReadyCoroutines { WaitForTheNextStop, GoFirst }

    /**
     * Passes both loops, delivering what is due, until [done] holds; fails past [within] of virtual time, and at once when
     * the loops pass more than [PassAllowance.PAIR] allows, as when a wake stays due and time creeps forward by [MIN_STEP]. A coroutine
     * still ready after a settle waits for the next stop, which may be a keep-alive a minute off; with [ReadyCoroutines.GoFirst] the stop is
     * [MIN_STEP] on instead, for a test whose readers hop through their dispatcher more often than a settle runs them.
     */
    suspend fun runUntil(
        within: Duration = 10.seconds,
        ready: ReadyCoroutines = ReadyCoroutines.WaitForTheNextStop,
        done: () -> Boolean,
    ) {
        val limit = clock.at.value + within.inWholeNanoseconds
        val window = PassWindow()
        stopping(limit) {
            while (true) {
                val due = settle()
                window.check(due)
                if (done()) return
                check(clock.at.value < limit) { "not done within $within of virtual time" }
                val next =
                    when (ready) {
                        ReadyCoroutines.WaitForTheNextStop -> nextStop(due)
                        ReadyCoroutines.GoFirst -> if (turns.othersReady()) clock.at.value + MIN_STEP else nextStop(due)
                    }
                advanceTo(next)
            }
        }
    }

    /**
     * Runs [length] of virtual time; fails at once when the loops pass more than [PassAllowance.PAIR] allows, as when a wake
     * stays due and time creeps forward by [MIN_STEP] at a time.
     */
    suspend fun runFor(length: Duration) {
        val until = clock.at.value + length.inWholeNanoseconds
        val window = PassWindow()
        stopping(until) {
            while (true) {
                val due = settle()
                window.check(due)
                if (clock.at.value >= until) return
                advanceTo(nextStop(due))
            }
        }
    }

    /**
     * Where each run in progress stops. A test may run the pair from a coroutine that another run drives: both move one clock, so
     * neither moves it past the time the other waits for.
     */
    private val stops = ArrayList<Long>()

    private inline fun stopping(
        at: Long,
        run: () -> Unit,
    ) {
        stops += at
        try {
            run()
        } finally {
            stops -= at
        }
    }

    /** The next time anything happens: a loop's [due], an arrival, the feed's timer or the end of a run. */
    private fun nextStop(due: Long): Long {
        val made = making?.at ?: Long.MAX_VALUE
        val next = minOf(due, nextArrival(), feedTimer.due(), made).coerceAtLeast(clock.at.value + MIN_STEP)
        return stops.fold(next) { first, stop -> if (stop > clock.at.value) minOf(first, stop) else first }
    }

    /**
     * Moves virtual time on by [length] with no pass in between, then passes both loops once: what fell due meanwhile runs
     * [length] late, as after a loop thread that was held or not run.
     */
    suspend fun stall(length: Duration) {
        advanceTo(clock.at.value + length.inWholeNanoseconds)
        settle()
    }

    /** One run's start: the passes it may spend follow from the virtual time and the datagrams since. */
    private inner class PassWindow {
        private val passesAtStart = passes
        private val startedAt = now()
        private val sentAtStart = sent.size

        fun check(due: Long) {
            val spent = passes - passesAtStart
            val allowed = PassAllowance.PAIR.allowed(now() - startedAt, (sent.size - sentAtStart).toLong())
            check(spent <= allowed) {
                "$spent passes in ${now() - startedAt} ns of virtual time with ${sent.size - sentAtStart} datagrams, at most $allowed " +
                    "(${PassAllowance.PAIR.describe()}), at ${now()} ns; the next wake is due at ${due - ORIGIN} ns"
            }
        }
    }

    private fun advanceTo(nanos: Long) {
        clock.at = Nanos(nanos)
        api.setThreadVirtualTimeNanos(nanos)
    }

    private fun nextArrival(): Long = link.nextArrival()

    /**
     * How long after its time a timed wait of the client's loop ends, as on a phone, whose waits count whole milliseconds and whose
     * core sleeps meanwhile. A datagram for the client, or work handed to its loop, still wakes it at once.
     */
    var clientTimersLate: Duration = Duration.ZERO

    /** The client loop's timed wait, while it is in one: it published its sleep as its own driver does. */
    private var clientSleep: ClientSleep? = null

    private class ClientSleep(
        /** When the late timer ends the wait, or [Long.MAX_VALUE]. */
        val until: Long,
        /** How often the loop's poller had been woken when the wait began. */
        val wakesBefore: Int,
    )

    private fun clientPass(now: Nanos): Long {
        if (clientTimersLate == Duration.ZERO || client.loop.life.load() is LoopLife.Stopped) return passOf(client.loop, now)
        val poller = client.loop.poller as FakePoller
        clientSleep?.let { sleep ->
            val woken = poller.wakes != sleep.wakesBefore || waiting.getValue(End.Client).isNotEmpty() || now.value >= sleep.until
            if (!woken) return sleep.until
            client.loop.port.endSleep()
            clientSleep = null
        }
        passes++
        val next = client.loop.pass(now)
        val until = next.fold({ Long.MAX_VALUE }, { maxOf(it, now.value) + clientTimersLate.inWholeNanoseconds })
        if (client.loop.port.beginSleep(next) == SleepPlan.Skip) {
            client.loop.port.endSleep()
            return now.value
        }
        clientSleep = ClientSleep(until, poller.wakes)
        return until
    }

    private suspend fun settle(): Long {
        var due = Long.MAX_VALUE
        repeat(ROUNDS) {
            while (true) {
                val datagram = link.takeDue(clock.at.value) ?: break
                when (val port = deliveredTo(datagram)) {
                    null -> Unit
                    else -> {
                        if (datagram.to == End.Server) receivedAtServer += Hop(now(), datagram.source, datagram.bytes)
                        waiting.getValue(datagram.to).addLast(Arrived(datagram.bytes, port, datagram.source))
                    }
                }
            }
            feedTimer.wake(clock.at)
            due = Long.MAX_VALUE
            turns.round(
                YIELDS,
                server = { due = minOf(due, passOf(server.loop, clock.at)) },
                client = { due = minOf(due, clientPass(clock.at)) },
            )
        }
        return due
    }

    /** One pass, and when [loop] needs the next: at once with work left in its port, for which a loop on a thread does not go to sleep. */
    private fun passOf(
        loop: Loop,
        now: Nanos,
    ): Long {
        // A loop that stopped has no thread any more.
        if (loop.life.load() is LoopLife.Stopped) return Long.MAX_VALUE
        passes++
        val next = loop.pass(now)
        val sleeps = loop.port.beginSleep(next)
        loop.port.endSleep()
        return when (sleeps) {
            SleepPlan.Await -> next.fold({ Long.MAX_VALUE }, { it })
            SleepPlan.Skip -> now.value
        }
    }

    /** The port a datagram arrives at the client on, or the client port it came from at the server; null when lost. */
    private fun deliveredTo(datagram: FakeDatagramLink.Wired): Int? {
        if (datagram.to == End.Server) return datagram.port
        if (leftDeaf && left?.key?.port == datagram.port && datagram.port != clientKey.port && datagram.port != second?.key?.port) {
            lostToDeafLeft++
            return null
        }
        if (holdLeft && left?.key?.port == datagram.port && datagram.port != clientKey.port && datagram.port != second?.key?.port) {
            heldLeft += Arrived(datagram.bytes, datagram.port, datagram.source)
            return null
        }
        val open = datagram.port == clientKey.port || datagram.port == second?.key?.port || datagram.port == left?.key?.port
        return when {
            open -> datagram.port
            delivery == Delivery.ToEnd -> clientKey.port
            else -> null
        }
    }

    /** The link loses every datagram [end] sent that has not arrived yet; returns how many. */
    fun loseInFlight(end: End): Int = link.loseInFlight(end)

    /** One end's socket on the link. */
    private inner class Socket(
        private val end: End,
    ) : EndpointLinks {
        override fun send(batch: SendBatch): BatchSent {
            for (n in 0 until batch.pending) {
                if (end == End.Client && clientSocketFull && batch.socketOf(n) == carrying) {
                    return BatchSent.UpTo(n, DatagramRefusal.NotNow.WouldBlock)
                }
                val went = leave(batch, n)
                if (went != BatchSent.All) return went
            }
            return BatchSent.All
        }

        override fun sendBesides(batch: SendBatch): Besides {
            if (end == End.Server) return Besides.OneSocket
            for (n in 0 until batch.pending) if (batch.socketOf(n) != carrying) leave(batch, n)
            return Besides.sentAllBut(carrying)
        }

        /** Datagram [n] of [batch] leaves from the socket its ticket names; the carrying one alone says what it refused. */
        private fun leave(
            batch: SendBatch,
            n: Int,
        ): BatchSent {
            // A second socket that has no room drops what it was given, as every io drops a second socket's refusal.
            if (end == End.Client && secondSocketFull && second?.ticket == batch.socketOf(n)) return BatchSent.All
            val written = batch.storage.toByteArray(batch.offsetOf(n), batch.lengthOf(n))
            val died = if (end == End.Client) dead[batch.socketOf(n)] else null
            // A second socket's refusal is dropped, as every io drops it; the carrying one's is told.
            if (died != null) {
                if (batch.socketOf(n) == carrying) {
                    return BatchSent.UpTo(n, died)
                } else {
                    return BatchSent.All
                }
            }
            sent += Sent(end, now(), written)
            val bytes = forge?.invoke(end, written) ?: written
            if (!link.admit(end, bytes.size)) return BatchSent.All
            val source =
                if (end == End.Client) {
                    // The client socket it leaves from: the one its ticket names, or none.
                    val ticket = batch.socketOf(n)
                    when {
                        ticket == carrying -> natSees(clientKey)
                        ticket == second?.ticket -> natSees(second!!.key)
                        ticket == left?.ticket && leftWrites == LeftWrites.BestEffort -> {
                            sentBeside += bytes.size
                            natSees(left!!.key)
                        }
                        ticket == left?.ticket -> {
                            leftTagged++
                            return BatchSent.All
                        }
                        else -> {
                            strayDatagrams++
                            return BatchSent.All
                        }
                    }
                } else {
                    serverKey
                }
            val port =
                if (end == End.Client) {
                    source.port
                } else {
                    when (val target = batch.targetOf(n)) {
                        is SendTarget.ServerReply -> {
                            repliedTo += Hop(now(), target.to, bytes)
                            if (target.to in unbound) return BatchSent.All
                            target.to.port
                        }
                        is SendTarget.ConnectedPeer -> clientKey.port
                    }
                }
            val pinned = port in pinnedPorts
            val host = source.withPort(0)
            // Its own address, whatever a NAT shows the server.
            if (end ==
                End.Client
            ) {
                networkOfPort[port] =
                    when (batch.socketOf(n)) {
                        carrying -> clientKey
                        left?.ticket -> left?.key ?: clientKey
                        else -> second?.key ?: clientKey
                    }.withPort(0)
            }
            if (networkOfPort[port] in darkNetworks || (end == End.Client && networkOfPort[port] in muteNetworks)) return BatchSent.All
            if (defaultMute && end == End.Client && !pinned) return BatchSent.All
            if (port in deadClientPorts || (defaultDark && !pinned) || (pinnedDark && pinned) || host in darkHosts) {
                if (end == End.Client && !pinned) lostOnDefault += bytes.size
                return BatchSent.All
            }
            if (!pinned && defaultLoss > 0.0 && lossDraws.nextDouble() < defaultLoss) return BatchSent.All
            link.carry(end, bytes, port, source, extra = if (pinned) Duration.ZERO else slowerHosts[host] ?: defaultSlower)
            return BatchSent.All
        }

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult =
            when {
                end == End.Server -> receiveOn(into, ANY_PORT)
                ticket == left?.ticket -> receiveLeft(into)
                ticket != carrying -> receiveBeside(into)
                throwing?.ticket == carrying -> thrownRead(into)
                else -> dead[carrying]?.let { refusedRead(it) } ?: receiveOn(into, clientKey.port)
            }

        private fun thrownRead(into: ReceiveBatch): ReceiveResult {
            val now = checkNotNull(throwing)
            if (now.saidBacklog) throw testIoFailure("the read failed")
            now.saidBacklog = true
            into.truncated(serverKey)
            return ReceiveResult.Backlog(0)
        }

        /** What waits for the socket beside the carrying one: a move's, or the one a landed move left. */
        private fun receiveBeside(into: ReceiveBatch): ReceiveResult =
            when (val now = second) {
                null -> receiveLeft(into)
                else ->
                    when (if (now.ticket in dead) SecondReads.Dead else secondReads) {
                        SecondReads.Normally -> receiveOn(into, now.key.port)
                        SecondReads.FailAfterARead ->
                            when (receiveOn(into, now.key.port)) {
                                is ReceiveResult.Got -> {
                                    secondReads = SecondReads.Normally
                                    refusedRead(DatagramRefusal.PeerRefusal.Unreachable.Port)
                                }
                                else -> ReceiveResult.Empty
                            }
                        SecondReads.Dead -> refusedRead(DatagramRefusal.LinkRefusal.Closed)
                    }
            }

        /** What waits for the socket a landed move left, while the client drains it. */
        private fun receiveLeft(into: ReceiveBatch): ReceiveResult {
            val held = left ?: return ReceiveResult.Empty
            leftFault?.let {
                leftFault = null
                return refusedRead(it)
            }
            if (floodLeft && leftFlooded < FLOOD_CAP) {
                repeat(into.capacity) { slot -> into.put(slot, ByteArray(FLOOD_BYTES), serverKey) }
                leftFlooded += into.capacity
                return ReceiveResult.Got(into.capacity)
            }
            val got = receiveOn(into, held.key.port)
            if (got is ReceiveResult.Got) leftReads += into.count
            return got
        }

        override fun settle(ticket: SocketTicket): Beside =
            when {
                making != null -> made()
                opensStayInTheMaking -> Beside.Arriving
                opensArriveThenFail -> Beside.Refused(Thrown(testIoFailure("the connection failed")))
                else -> Beside.Unsupported
            }

        /** The socket being made once its time came; until then it still is. */
        private fun made(): Beside {
            val now = making ?: return Beside.Unsupported
            if (clock.at.value < now.at) return Beside.Arriving
            making = null
            return now.open()
        }

        /** What waits for the client socket on [port], or for the server. */
        private fun receiveOn(
            into: ReceiveBatch,
            port: Int,
        ): ReceiveResult {
            val queue = waiting.getValue(end)
            var got = 0
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val arrived = iterator.next()
                if (end == End.Client && arrived.port != port) continue
                if (got == into.capacity) break
                iterator.remove()
                into.put(got++, arrived.bytes, if (end == End.Client) serverKey else arrived.from)
            }
            return if (got > 0) ReceiveResult.Got(got) else ReceiveResult.Empty
        }

        override fun probe(): SocketProbe = if (end == End.Client && carrying in dead) SocketProbe.Closed else SocketProbe.Open

        /**
         * The client's second socket opens on the next port, or on the port a test queued ([movePorts]): the server sees
         * its datagrams come from there.
         */
        override fun open(
            ticket: SocketTicket,
            bind: PeerKey,
            pin: SocketPin,
        ): Beside {
            pins += pin
            if (refusePins && pin is SocketPin.Network) return Beside.Unpinnable
            opensAsked++
            bindsAsked += bind
            openedAt += now()
            if (opensTake > Duration.ZERO) {
                making = Making(clock.at.value + opensTake.inWholeNanoseconds) { opened(ticket, pin) }
                return Beside.Arriving
            }
            return opened(ticket, pin)
        }

        /** Where the last second socket was asked to bind. */
        private fun asked(): PeerKey = bindsAsked.last()

        /** The client's second socket is open, or refused as the test says. */
        private fun opened(
            ticket: SocketTicket,
            pin: SocketPin,
        ): Beside {
            openAnswers.removeFirstOrNull()?.let { return it }
            if (refuseOpens) return Beside.Refused(Thrown(testBindFailure("Can't assign requested address")))
            if (opensArriveThenFail || opensStayInTheMaking) return Beside.Arriving
            val port = movePorts.removeFirstOrNull() ?: (maxOf(clientKey.port, nextPort) + 1)
            val bound = boundAt
            val host =
                moveHosts.removeFirstOrNull()
                    ?: when {
                        pin is SocketPin.Network -> pinnedHost
                        bound == null -> unpinnedHost ?: clientKey
                        else -> bound(asked(), port) ?: return Beside.Refused(Thrown(testBindFailure("Can't assign requested address")))
                    }
            val key = host.withPort(port)
            nextPort = key.port
            // A second opened while one is still open would be a third socket.
            clientSockets = if (second == null && left == null) 2 else 3
            second = Second(key, ticket)
            if (pin is SocketPin.Network) pinnedPorts += key.port
            mostClientSockets = maxOf(mostClientSockets, clientSockets)
            return Beside.Opened(key)
        }

        override fun carry(
            ticket: SocketTicket,
            left: LeftWrites,
        ) {
            val beside = this@VirtualPair.left
            val now = (if (beside?.ticket == ticket) beside else second) ?: return
            if (now === second) second = null
            this@VirtualPair.left = Second(clientKey, carrying)
            leftWrites = left
            promotedAt = now()
            promotions++
            idleRecvAtPromotion = clientIdlePathsRecv()
            clientKey = now.key
            carrying = now.ticket
            clientSockets = 2
        }

        override fun close(ticket: SocketTicket) {
            making = null
            if (left != null && (second == null || left?.ticket == ticket)) {
                left = null
                clientSockets = 1
                leftsClosed++
                return
            }
            if (second == null) return
            second = null
            clientSockets = 1
            secondsClosed++
        }

        override fun close(): SocketClosed {
            if (end == End.Client) {
                second = null
                left = null
                clientSockets = 0
            }
            return SocketClosed
        }
    }

    /** The client's api: counts every datagram handed to its quiche. */
    private inner class CountingClientApi(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun connRecv(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            info: QuicheRecvInfo,
        ): Int {
            clientRecvs++
            clientConn = conn
            return inner.connRecv(conn, buf, bufLen, info)
        }
    }

    companion object {
        /** Bytes of each datagram of the left flood: junk the connection drops. */
        private const val FLOOD_BYTES = 20

        /** The flood ends here, so a loop that never stops reading it fails a test and does not hang it. */
        const val FLOOD_CAP = 100_000

        private const val ORIGIN = 1_000_000_000L

        /** How much virtual time a failed test's handlers get to finish their goodbyes. */
        private val FAILURE_DRAIN = 60.seconds
        private const val ANY_PORT = -1
        private const val FIRST_CLIENT_PORT = 20_000
        private const val PORTS_PER_CLIENT = 200
        private const val PORTS = 65_536
        private const val MOST_PATHS = 16L
        private const val MIN_STEP = 1_000L
        private const val LOSS_SEED = 20_261_225L
        private const val ROUNDS = 4
        private const val YIELDS = 4

        /**
         * Builds the pair with [options] on both ends, the server on [serverFactory]'s memory, runs [body] once the
         * client's handshake completed, and stops both.
         */
        fun with(
            options: QuicClientOptions,
            standby: StandbySource = StandbySource.None,
            oneWay: Duration = 30.milliseconds,
            tls: QuicTlsConfig = platformTlsConfig(),
            /** The server's configuration, on the clocks it is given: the pair's. */
            serverConfig: (Clocks) -> ServerConfig = { ServerConfig(clocks = it) },
            delivery: Delivery = Delivery.ToEnd,
            /** The seed of the link's draws: loss, jitter, reordering and duplication replay from it. */
            linkSeed: Long = 1L,
            /** What the network does from the first datagram: the handshake runs over it too. */
            network: FakeDatagramLink.() -> Unit = {},
            start: PairStart = PairStart.Established,
            clientApi: (QuicheApi) -> QuicheApi = { it },
            serverApi: (QuicheApi) -> QuicheApi = { it },
            /** The server's own options, made from [options]: a test may give the ends different idle timeouts. */
            serverOptions: (QuicServerOptions) -> QuicServerOptions = { it },
            sight: (LoopClock) -> NetworkSight = { NetworkSight.Unobserved },
            serverFactory: BufferFactory = leakedMemory(),
            clientFactory: BufferFactory = leakedMemory(),
            /** The payload both ends' interfaces carry, which they advertise and probe up to; unknown sizes them by [options]. */
            ceiling: PathCeiling = PathCeiling.Unknown,
            /** What runs next where more than one thing could: a test that forces a race names it. */
            order: TurnOrder = TurnOrder.Stated,
            /** What the client's connect knows of the network its socket is on. */
            openedOn: OpenedOn = OpenedOn.Unknown,
            /** [ClockBase.Libquiche] obeys the send times quiche's pacer asks for, as a real connection does; the pair's default sends at once. */
            base: ClockBase = ClockBase.Own,
            /** How long the client's pauses are. */
            spread: Spread = AS_MEANT,
            /** Whether the client may go around a VPN. */
            around: AroundVpn = QUIC_AROUND_VPN,
            /** When it moves into a VPN that came up beside it. */
            into: IntoVpn = IntoVpn.WhenBetter,
            /** Which networks the client may be on, and what is beside them. */
            routes: SocketRoutes = SocketRoutes.OfTheSystem,
            /** How the client's first socket was pinned: to a radio's network beside the default one, or to none. */
            pin: SocketPin = SocketPin.Default,
            body: suspend CoroutineScope.(VirtualPair) -> Unit,
        ) = recordedBlocking {
            val taped = platformQuicheApi()
            val seat = TapeBook.seat()
            val turns = SimTurns(TapeBook.order(order), seat.sink())
            val pair = VirtualPair(oneWay, OverlapCheckQuicheApi(taped, turns), delivery, linkSeed, seat, turns, base)
            turns.run {
                pair.link.network()
                pair.clock.tap = seat.clockTap()
                val api = pair.api
                api.setThreadVirtualTimeNanos(ORIGIN)
                try {
                    pair.server =
                        replayServer(
                            serverApi(DrivenClockApi(api)),
                            serverOptions(options.forServer()),
                            serverFactory,
                            seat.io(pair.Socket(End.Server)),
                            pair.clock,
                            tls,
                            serverConfig(pair.clocks()),
                            ceiling,
                        )
                    pair.serverKey = peerKeyOf(LOCALHOST, pair.server.port)
                    pair.client =
                        replayClient(
                            clientApi(pair.CountingClientApi(api)),
                            pair.isolated(options),
                            clientFactory,
                            seat.io(pair.Socket(End.Client)),
                            pair.clock,
                            pair.clocks(),
                            pair.server.port,
                            1L,
                            LinkClass.Ethernet,
                            openedOn = openedOn,
                            standby = standby,
                            sight = sight,
                            ceiling =
                                when (ceiling) {
                                    is PathCeiling.Known -> ReceiveCeiling.OfPath(ceiling.payload)
                                    is PathCeiling.Unknown -> ReceiveCeiling.OfOptions
                                },
                            onLink = pair::freshAddress,
                            spread = spread,
                            around = around,
                            into = into,
                            routes = routes,
                            pin = pin,
                        )
                    pair.clientKey = pair.client.local
                    pair.client.parts.start()
                    if (start == PairStart.Started) return@run pair.running(this, body)
                    pair.runUntil {
                        pair.client.connection.end() is EdgeEnd.Open &&
                            pair.client.connection.state.value
                                .isEstablished()
                    }
                    // The server establishes once the client's last handshake flight arrives, and both acknowledge it.
                    pair.runFor(oneWay * 4)
                    pair.running(this, body)
                } finally {
                    // A pair whose client never started has nothing to stop, and the reason it did not start goes out.
                    if (pair.started()) pair.stop()
                    api.clearThreadVirtualTime()
                }
            }
            val strays = turns.strays()
            check(strays.isEmpty()) { "another thread stepped into this pair, whose order is then not its own: ${strays.joinToString()}" }
        }
    }

    /**
     * Runs [body]. When it throws (a failed assertion), what the test launched is cancelled and the pair's clock is driven until
     * it has finished, so a handler's goodbye that waits on the virtual clock ends, and the run fails with the test's own
     * exception at once: it used to wait for a clock nothing advanced. A handler still running after [FAILURE_DRAIN] of virtual
     * time is left to the scope's end, and the exception still surfaces.
     */
    private suspend fun running(
        scope: CoroutineScope,
        body: suspend CoroutineScope.(VirtualPair) -> Unit,
    ) {
        try {
            scope.body(this)
        } catch (failure: Throwable) {
            val children =
                scope.coroutineContext[Job]
                    ?.children
                    ?.toList()
                    .orEmpty()
            children.forEach { it.cancel() }
            try {
                runUntil(FAILURE_DRAIN) { children.all { it.isCompleted } }
            } catch (drain: Throwable) {
                if (drain !== failure) failure.addSuppressed(drain)
            }
            throw failure
        }
    }

    /**
     * The client closes and a new one, with [options], takes its place on the link from a port of its own. Its first
     * flight goes out in the next pass; [ReplayClient.offer] says whether it waits for 0-RTT.
     */
    suspend fun reconnect(
        options: QuicClientOptions,
        openedOn: OpenedOn = OpenedOn.Unknown,
        into: IntoVpn = IntoVpn.WhenBetter,
        wrapApi: (QuicheApi) -> QuicheApi = { it },
    ): ReplayClient {
        val old = client
        old.connection.closeNow(com.ditchoom.quic.QuicError.NoError)
        runUntil { old.connection.end() is EdgeEnd.Ended }
        // No connect ran for this client: the server's chain its handshake kept is let go here, as a connect lets it go.
        old.check().letGo()
        old.loop.close(Runnable { old.handlers.stop() })
        old.loop.run()
        old.scope.cancel()
        loseInFlight(End.Server)
        loseInFlight(End.Client)
        val own = isolated(options)
        val tickets = CacheAsk.of(own, Host("localhost"), Port(server.port), ClientIdentityLoan.Anonymous, clocks().monotonic)
        // A connect waits a moment for its cache; the pair's time stands still meanwhile, so the cache answers in it.
        if (own.sessionStore is QuicSessionStore.Supplied) outside { tickets.over.join() }
        client =
            replayClient(
                wrapApi(CountingClientApi(api)),
                own,
                leakedMemory(),
                seat.io(Socket(End.Client)),
                clock,
                clocks(),
                server.port,
                ++seeds,
                LinkClass.Ethernet,
                tickets = tickets,
                onLink = ::freshAddress,
                openedOn = openedOn,
                into = into,
            )
        clientKey = client.local
        carrying = SocketTicket.FIRST
        second = null
        left = null
        clientSockets = 1
        client.parts.start()
        return client
    }

    private var seeds = 1L

    private var clients = 0

    /**
     * The address a new client has on the link: a port of the pair's own, which no client before it had, with room above it for the ports its
     * moves take. The port the host's stack gave the socket is a draw, and it may give the next client the port the last one left: one a
     * test had declared dead ([deadClientPorts]).
     */
    private fun freshAddress(bound: PeerKey): PeerKey {
        val port = FIRST_CLIENT_PORT + clients++ * PORTS_PER_CLIENT
        check(port + PORTS_PER_CLIENT <= PORTS) { "the pair has no port left for client number $clients" }
        return bound.withPort(port)
    }

    /** The server's loop runs its stop now, as a restart's first half does; the pair stops it again at its end. */
    fun stopServer() {
        server.loop.close(Runnable { server.handlers.stop() })
        server.loop.run()
    }

    /** The server stops and a new one, with [options], takes its place on the link; the client must reconnect. */
    suspend fun restartServer(options: QuicServerOptions) {
        stopServer()
        loseInFlight(End.Server)
        loseInFlight(End.Client)
        server =
            replayServer(
                api,
                options,
                leakedMemory(),
                seat.io(Socket(End.Server)),
                clock,
                platformTlsConfig(),
                ServerConfig(clocks = clocks()),
            )
        serverKey = peerKeyOf(LOCALHOST, server.port)
    }

    /** Tickets this pair's clients keep and offer: the pair's own, so none from another test's server on a reused port. */
    private val sessions = QuicSessionMemory(Clocks.System)

    /** [options] with the process's default session store made this pair's own; a test's own store stays. */
    fun isolated(options: QuicClientOptions): QuicClientOptions =
        if (options.sessionStore === QuicSessionStore.Default) options.withSessionStore(QuicSessionStore.InMemory(sessions)) else options

    /** Waits for what the core did off the pair's thread by design, as an application's session store it calls: see [SimTurns.outside]. */
    suspend fun <T> outside(wait: suspend () -> T): T = turns.outside(wait)

    /** The server's accepted connection, offered in a pass; the wall clock bounds the wait of a test whose server never offers one. */
    suspend fun accept(): CoreConnection = withTimeout(10.seconds) { server.accept() }.also { accepted += it }

    /** The connections the server offered: the application's, so closed with the pair, which hands back what each still holds. */
    private val accepted = ArrayList<CoreConnection>()

    private fun started(): Boolean = this::client.isInitialized

    private fun stop() {
        accepted.forEach { it.abandon(com.ditchoom.quic.QuicError.NoError) }
        client.check().letGo()
        client.connection.abandon(com.ditchoom.quic.QuicError.NoError)
        client.loop.close(Runnable { client.handlers.stop() })
        client.loop.run()
        server.loop.close(Runnable { server.handlers.stop() })
        server.loop.run()
        client.scope.cancel()
    }
}

private fun com.ditchoom.quic.quiche.core.edge.ConnectionPhase.isEstablished(): Boolean =
    this is com.ditchoom.quic.quiche.core.edge.ConnectionPhase.Established

/**
 * [inner] with no clock pin bound to it, so a server whose clock stands in for libquiche's still leaves quiche on the clock the pair
 * drives: the pin's probe lets go of the thread's clock, which would leave the server's first calls on the machine's.
 */
private class DrivenClockApi(
    inner: QuicheApi,
) : QuicheApi by inner

/**
 * A [FeedTimer] on a rig's virtual clock: its waits are woken by the rig's runs once the clock reaches them. A wait of the rig's own thread is
 * a stop of its time ([due]). What another thread waits for, as a recording that is handed on beside the connection, is woken by the time that
 * passes and never moves it: when that thread comes is no part of the rig's order.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PairTimer(
    private val clock: () -> Nanos,
) : FeedTimer {
    private sealed interface Sleep {
        val at: Long
        val woken: CompletableDeferred<Unit>

        class OfTheRig(
            override val at: Long,
            override val woken: CompletableDeferred<Unit>,
        ) : Sleep

        class OfAnotherThread(
            override val at: Long,
            override val woken: CompletableDeferred<Unit>,
        ) : Sleep
    }

    private val owner = currentThreadId()
    private val sleeping = AtomicReference<List<Sleep>>(emptyList())

    /** How many waits of the rig's own ran out: each a wake of the feed or of a test's coroutine. */
    var wakes = 0L
        private set

    /** How long the device slept, all in all, while the pair's clock stood still. */
    var slept = 0L

    override fun now(): Nanos = clock()

    override fun sleepless(): Nanos = clock() + slept

    override suspend fun until(at: Nanos) {
        if (at <= now()) return
        val woken = CompletableDeferred<Unit>()
        val sleep = if (currentThreadId() == owner) Sleep.OfTheRig(at.value, woken) else Sleep.OfAnotherThread(at.value, woken)
        sleeping.update { it + sleep }
        // The time may have come between the first look and the list.
        if (at <= now()) woken.complete(Unit)
        try {
            woken.await()
        } finally {
            sleeping.update { it - sleep }
        }
    }

    fun due(): Long =
        sleeping
            .load()
            .filterIsInstance<Sleep.OfTheRig>()
            .minOfOrNull { it.at } ?: Long.MAX_VALUE

    fun wake(now: Nanos) {
        for (sleep in sleeping.load()) {
            if (sleep.at <= now.value && sleep.woken.complete(Unit) && sleep is Sleep.OfTheRig) wakes++
        }
    }
}
