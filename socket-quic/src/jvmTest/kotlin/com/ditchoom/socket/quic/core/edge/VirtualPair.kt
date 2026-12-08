package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.quic.LinkClass
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicSessionMemory
import com.ditchoom.socket.quic.QuicSessionStore
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.QuicheRecvInfo
import com.ditchoom.socket.quic.ReceiveCeiling
import com.ditchoom.socket.quic.SendTarget
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.clearThreadVirtualTime
import com.ditchoom.socket.quic.core.demux.ServerConfig
import com.ditchoom.socket.quic.core.loop.Loop
import com.ditchoom.socket.quic.core.testing.VirtualClock
import com.ditchoom.socket.quic.core.time.LoopClock
import com.ditchoom.socket.quic.core.udp.ArrivedOn
import com.ditchoom.socket.quic.core.udp.BatchCapability
import com.ditchoom.socket.quic.core.udp.Beside
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.ReceiveBatch
import com.ditchoom.socket.quic.core.udp.ReceiveBatchResult
import com.ditchoom.socket.quic.core.udp.ReceiveBuffer
import com.ditchoom.socket.quic.core.udp.Reopened
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import com.ditchoom.socket.quic.core.udp.SocketClosed
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketProbe
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.quic.core.udp.Thrown
import com.ditchoom.socket.quic.core.udp.UdpError
import com.ditchoom.socket.quic.core.udp.toPathKey
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.quic.replay.conditions.LOCALHOST
import com.ditchoom.socket.quic.replay.conditions.ReplayClient
import com.ditchoom.socket.quic.replay.conditions.replayClient
import com.ditchoom.socket.quic.replay.conditions.replayServer
import com.ditchoom.socket.quic.setThreadVirtualTimeNanos
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.net.InetSocketAddress
import java.nio.Buffer
import java.util.PriorityQueue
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
 */
internal class VirtualPair private constructor(
    var oneWay: Duration,
    private val api: QuicheApi,
    private val delivery: Delivery,
) {
    val clock = VirtualClock(Nanos(ORIGIN))
    private val inFlight = PriorityQueue<InFlight>(compareBy<InFlight>({ it.arrives }, { it.order }))
    private var order = 0L
    private val waiting = mapOf(End.Client to ArrayDeque<Arrived>(), End.Server to ArrayDeque())

    /** A datagram that reached an end: from the client's port [port] at the server, to it at the client; sent from [from]. */
    private class Arrived(
        val bytes: ByteArray,
        val port: Int,
        val from: PathKey,
    )

    /** Every datagram either end sent, in order, the lost ones included. */
    val sent = ArrayList<Sent>()
    private val dropping = mutableMapOf(End.Client to 0, End.Server to 0)

    /** The largest datagram the link carries, its MTU less the headers; a larger one is sent and lost, as DF makes it. */
    var carries: Int = Int.MAX_VALUE

    /** The link loses the next [count] datagrams [end] sends. */
    fun lose(
        end: End,
        count: Int,
    ) {
        dropping[end] = count
    }

    private val held = mapOf(End.Client to ArrayList<InFlight>(), End.Server to ArrayList())
    private val holding = HashSet<End>()

    /** The link holds what [end] sends from now on until [release]. */
    fun hold(end: End) {
        holding += end
    }

    /** What [end] sent while held arrives now, at the other end's sockets, before the next pass reads them. */
    fun deliverHeldNow(end: End) {
        holding -= end
        for (datagram in held.getValue(end)) {
            when (val port = deliveredTo(datagram)) {
                null -> Unit
                else -> waiting.getValue(datagram.to).addLast(Arrived(datagram.bytes, port, datagram.source))
            }
        }
        held.getValue(end).clear()
    }

    /** What [end] sent while held leaves now, in order, and arrives together: one receive batch at the other end. */
    fun release(end: End) {
        holding -= end
        val arrives = clock.at.value + oneWay.inWholeNanoseconds
        val sent = held.getValue(end)
        for (datagram in sent) inFlight.add(InFlight(arrives, order++, datagram.to, datagram.bytes, datagram.port, datagram.source))
        held.getValue(end).clear()
    }

    /** How many datagrams the link holds from [end]. */
    fun heldFrom(end: End): Int = held.getValue(end).size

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

    /** How many second sockets the client's loop asked its io for. */
    var opensAsked = 0
        private set

    /** Whether reopening the client's second socket fails, as at an address its new network does not hold. */
    var refuseSecondReopen = false

    /** Whether reopening the client's carrying socket fails, as at an address its new network does not hold. */
    var refuseCarryingReopen = false

    /** How many times the client's loop reopened its carrying socket. */
    var carryingReopens = 0
        private set

    /** How many times the client's loop reopened its second socket. */
    var secondReopens = 0
        private set

    /** The ticket of the client's second socket, while the loop holds one. */
    fun secondTicket(): SocketTicket = second?.ticket ?: throw AssertionError("no second socket")

    /** The addresses the client's next second sockets bind to, as on another interface; its own address when empty. */
    val moveHosts = ArrayDeque<PathKey>()

    private var moveNetworks = 0L

    /** A network no move of this pair named before: a move toward it is a new ask, never one an open move serves. */
    fun freshNetwork(): NetworkId = NetworkId.Link(NetworkKind.Wifi, 100L + ++moveNetworks)

    /** How the client's second socket reads. */
    var secondReads = SecondReads.Normally

    /** Client ports the link carries nothing from or to, as a network that took the address and routes none of it. */
    val deadClientPorts = HashSet<Int>()

    /** The client's second socket, while its loop holds one beside the carrying one. */
    private class Second(
        val key: PathKey,
        val ticket: SocketTicket,
    )

    private var second: Second? = null

    /** The socket a landed move left, while the client's loop drains it. */
    private var left: Second? = null

    /** Datagrams the client read on the socket a landed move left. */
    var leftReads = 0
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

    /** Whether the client's sockets pinned to a network carry nothing either, as a standby link that answers nothing. */
    var pinnedDark = false

    /** The address the server sees a client socket's datagrams come from: a NAT that rebinds changes it. */
    var natSees: (PathKey) -> PathKey = { it }

    /** How many passes the pair's loops made, both ends: a bound on a long run's work. */
    var passes = 0L
        private set

    /** Whether the client's io refuses to pin a socket, as the native stack does. */
    var refusePins = false

    /** The address a pinned second socket binds to, as the standby link's interface: the pair's own until a test names one. */
    var pinnedHost: PathKey = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000003L)

    /** The address an unpinned second socket binds to when a test names one: the default route's interface. */
    var unpinnedHost: PathKey? = null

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
    fun clientFirstPath(): com.ditchoom.socket.quic.QuicPathStats = api.connPathStats(clientConn, 0) ?: error("the client has no path")

    fun clientScidsLeft(): Long = api.connScidsLeft(clientConn)

    /** The port the client's socket is bound to now. */
    fun clientPort(): Int = clientKey.port

    lateinit var server: CoreServer
        private set
    lateinit var client: ReplayClient
        private set
    private lateinit var serverKey: PathKey
    private lateinit var clientKey: PathKey
    private var nextPort = 0

    /** Virtual nanoseconds since the pair started. */
    fun now(): Long = clock.at.value - ORIGIN

    /** The datagrams [end] sent at or after [from] nanoseconds. */
    fun sentBy(
        end: End,
        from: Long = 0L,
    ): List<Sent> = sent.filter { it.from == end && it.at >= from }

    /** Passes both loops, delivering what is due, until [done] holds; fails past [within] of virtual time. */
    suspend fun runUntil(
        within: Duration = 10.seconds,
        done: () -> Boolean,
    ) {
        val limit = now() + within.inWholeNanoseconds
        while (true) {
            val due = settle()
            if (done()) return
            check(now() < limit) { "not done within $within of virtual time" }
            advanceTo(minOf(due, nextArrival(), feedTimer.due(), clock.at.value + limit - now()).coerceAtLeast(clock.at.value + MIN_STEP))
        }
    }

    /** Runs [length] of virtual time. */
    suspend fun runFor(length: Duration) {
        val until = clock.at.value + length.inWholeNanoseconds
        while (true) {
            val due = settle()
            if (clock.at.value >= until) return
            advanceTo(minOf(due, nextArrival(), feedTimer.due(), until).coerceAtLeast(clock.at.value + MIN_STEP).coerceAtMost(until))
        }
    }

    private fun advanceTo(nanos: Long) {
        clock.at = Nanos(nanos)
        api.setThreadVirtualTimeNanos(nanos)
    }

    private fun nextArrival(): Long = if (inFlight.isEmpty()) Long.MAX_VALUE else inFlight.peek().arrives

    private suspend fun settle(): Long {
        var due = Long.MAX_VALUE
        repeat(ROUNDS) {
            while (inFlight.isNotEmpty() && inFlight.peek().arrives <= clock.at.value) {
                val datagram = inFlight.poll()
                when (val port = deliveredTo(datagram)) {
                    null -> Unit
                    else -> waiting.getValue(datagram.to).addLast(Arrived(datagram.bytes, port, datagram.source))
                }
            }
            val now = clock.at
            feedTimer.wake(now)
            due = minOf(passOf(server.loop, now), passOf(client.loop, now))
            repeat(YIELDS) { yield() }
        }
        return due
    }

    private fun passOf(
        loop: Loop,
        now: Nanos,
    ): Long {
        passes++
        return loop.pass(now).fold({ Long.MAX_VALUE }, { it })
    }

    /** The port a datagram arrives at the client on, or the client port it came from at the server; null when lost. */
    private fun deliveredTo(datagram: InFlight): Int? {
        if (datagram.to == End.Server) return datagram.port
        val open = datagram.port == clientKey.port || datagram.port == second?.key?.port || datagram.port == left?.key?.port
        return when {
            open -> datagram.port
            delivery == Delivery.ToEnd -> clientKey.port
            else -> null
        }
    }

    private class InFlight(
        val arrives: Long,
        val order: Long,
        val to: End,
        val bytes: ByteArray,
        /** The client port it is addressed to, or, toward the server, the client port it was sent from. */
        val port: Int,
        /** The address of the socket that sent it, whichever socket carries the connection when it arrives. */
        val source: PathKey,
    )

    /** The link loses every datagram [end] sent that has not arrived yet; returns how many. */
    fun loseInFlight(end: End): Int {
        val toward = if (end == End.Client) End.Server else End.Client
        val lost = inFlight.filter { it.to == toward }
        inFlight.removeAll(lost.toSet())
        return lost.size
    }

    /** One end's socket on the link. */
    private inner class Socket(
        private val end: End,
    ) : DatagramBatchIo {
        override val capability: BatchCapability = BatchCapability.OneByOne

        override fun send(batch: SendBatch): SendBatchResult {
            val view = (batch.storage.owner.unwrapFully() as BaseJvmBuffer).byteBuffer.duplicate()
            for (n in 0 until batch.pending) {
                (view as Buffer).limit(batch.offsetOf(n) + batch.lengthOf(n)).position(batch.offsetOf(n))
                val bytes = ByteArray(batch.lengthOf(n))
                view.get(bytes)
                sent += Sent(end, now(), bytes)
                if (bytes.size > carries) continue
                if (dropping.getValue(end) > 0) {
                    dropping[end] = dropping.getValue(end) - 1
                    continue
                }
                val to = if (end == End.Client) End.Server else End.Client
                val source =
                    if (end == End.Client) {
                        // The client socket it leaves from: the one its ticket names, or none.
                        val ticket = batch.socketOf(n)
                        when {
                            ticket == carrying -> natSees(clientKey)
                            ticket == second?.ticket -> natSees(second!!.key)
                            ticket == left?.ticket -> {
                                leftTagged++
                                continue
                            }
                            else -> {
                                strayDatagrams++
                                continue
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
                            is SendTarget.ServerReply -> target.to.port
                            is SendTarget.ConnectedPeer -> clientKey.port
                        }
                    }
                val pinned = port in pinnedPorts
                if (port in deadClientPorts || (defaultDark && !pinned) || (pinnedDark && pinned)) continue
                val datagram = InFlight(clock.at.value + oneWay.inWholeNanoseconds, order++, to, bytes, port, source)
                if (end in holding) held.getValue(end).add(datagram) else inFlight.add(datagram)
            }
            return SendBatchResult.AllTaken
        }

        override fun receive(into: ReceiveBatch): ReceiveBatchResult =
            if (end == End.Client) receiveOn(into, clientKey.port) else receiveOn(into, ANY_PORT)

        override fun receiveSecond(into: ReceiveBatch): ReceiveBatchResult =
            when (val now = second) {
                null -> receiveLeft(into)
                else ->
                    when (secondReads) {
                        SecondReads.Normally -> receiveOn(into, now.key.port)
                        SecondReads.FailAfterARead ->
                            when (receiveOn(into, now.key.port)) {
                                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotLast -> {
                                    secondReads = SecondReads.Normally
                                    ReceiveBatchResult.Failed(UdpError.PortUnreachable)
                                }
                                else -> ReceiveBatchResult.Nothing
                            }
                        SecondReads.Dead -> ReceiveBatchResult.Failed(UdpError.SocketClosed)
                    }
            }

        /** What waits for the socket a landed move left, while the client drains it. */
        private fun receiveLeft(into: ReceiveBatch): ReceiveBatchResult {
            val held = left ?: return ReceiveBatchResult.Nothing
            val got = receiveOn(into, held.key.port)
            if (got is ReceiveBatchResult.Got || got is ReceiveBatchResult.GotLast) leftReads += into.count
            return got
        }

        override fun reopenSecond(): Reopened {
            secondReopens++
            return if (refuseSecondReopen) {
                Reopened.Refused(
                    Thrown(java.net.BindException("Can't assign requested address")),
                )
            } else {
                Reopened.SameEndpoint
            }
        }

        override fun settleBeside(): Beside =
            when {
                opensStayInTheMaking -> Beside.Arriving
                opensArriveThenFail -> Beside.Refused(Thrown(java.io.IOException("the connection failed")))
                else -> Beside.Unsupported
            }

        /** What waits for the client socket on [port], or for the server. */
        private fun receiveOn(
            into: ReceiveBatch,
            port: Int,
        ): ReceiveBatchResult {
            val queue = waiting.getValue(end)
            var got = 0
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val arrived = iterator.next()
                if (end == End.Client && arrived.port != port) continue
                val buffer = into.take()
                if (buffer !is ReceiveBuffer) break
                iterator.remove()
                val bytes = arrived.bytes
                val view = (buffer.bytes.owner.unwrapFully() as BaseJvmBuffer).byteBuffer
                (view as Buffer).clear()
                view.put(bytes)
                val from = if (end == End.Client) serverKey else arrived.from
                into.received(buffer, bytes.size, from, ArrivedOn.Unreported)
                got++
            }
            return if (got > 0) ReceiveBatchResult.Got else ReceiveBatchResult.Nothing
        }

        override fun probe(): SocketProbe = SocketProbe.Open

        override fun reopen(): Reopened {
            if (end == End.Server) return Reopened.SameEndpoint
            carryingReopens++
            return if (refuseCarryingReopen) {
                Reopened.Refused(Thrown(java.net.BindException("Can't assign requested address")))
            } else {
                Reopened.SameEndpoint
            }
        }

        /**
         * The client's second socket opens on the next port, or on the port a test queued ([movePorts]): the server sees
         * its datagrams come from there.
         */
        override fun openBeside(
            bind: PathKey,
            ticket: SocketTicket,
            pin: SocketPin,
        ): Beside {
            pins += pin
            if (refusePins && pin is SocketPin.Network) return Beside.Unpinnable
            opensAsked++
            if (refuseOpens) return Beside.Refused(Thrown(java.net.BindException("Can't assign requested address")))
            if (opensArriveThenFail || opensStayInTheMaking) return Beside.Arriving
            val host = moveHosts.removeFirstOrNull() ?: if (pin is SocketPin.Network) pinnedHost else unpinnedHost ?: clientKey
            val key = host.copy(port = movePorts.removeFirstOrNull() ?: (maxOf(clientKey.port, nextPort) + 1))
            nextPort = key.port
            // A second opened while one is still open would be a third socket.
            clientSockets = if (second == null && left == null) 2 else 3
            second = Second(key, ticket)
            if (pin is SocketPin.Network) pinnedPorts += key.port
            mostClientSockets = maxOf(mostClientSockets, clientSockets)
            return Beside.Opened(key)
        }

        override fun promote() {
            val now = second ?: return
            left = Second(clientKey, carrying)
            promotedAt = now()
            idleRecvAtPromotion = clientIdlePathsRecv()
            clientKey = now.key
            carrying = now.ticket
            second = null
            clientSockets = 2
        }

        override fun closeSecond() {
            if (second == null && left != null) {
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
        private const val ORIGIN = 1_000_000_000L
        private const val ANY_PORT = -1
        private const val MOST_PATHS = 16L
        private const val MIN_STEP = 1_000L
        private const val ROUNDS = 4
        private const val YIELDS = 4

        /**
         * Builds the pair with [options] on both ends, the server on [serverFactory]'s memory, runs [body] once the
         * client's handshake completed, and stops both.
         */
        fun with(
            options: QuicOptions,
            standby: StandbySource = StandbySource.None,
            oneWay: Duration = 30.milliseconds,
            tls: QuicTlsConfig = coreTlsConfig(),
            serverConfig: ServerConfig = ServerConfig(),
            delivery: Delivery = Delivery.ToEnd,
            start: PairStart = PairStart.Established,
            clientApi: (QuicheApi) -> QuicheApi = { it },
            serverApi: (QuicheApi) -> QuicheApi = { it },
            sight: (LoopClock) -> NetworkSight = { NetworkSight.Unobserved },
            serverFactory: BufferFactory = BufferFactory.Default,
            /** The payload both ends' interfaces carry, which they advertise and probe up to; unknown sizes them by [options]. */
            ceiling: PathCeiling = PathCeiling.Unknown,
            body: suspend CoroutineScope.(VirtualPair) -> Unit,
        ) = recordedBlocking {
            val api = loadQuicheApi()
            val pair = VirtualPair(oneWay, api, delivery)
            api.setThreadVirtualTimeNanos(ORIGIN)
            try {
                pair.server =
                    // A server keeps no standby link: the client's ask of one is not the server's to refuse.
                    replayServer(
                        serverApi(api),
                        options.copy(standbyLink = StandbyLink.OnDemand),
                        serverFactory,
                        pair.Socket(End.Server),
                        pair.clock,
                        tls,
                        serverConfig,
                        ceiling,
                    )
                pair.serverKey = InetSocketAddress(LOCALHOST, pair.server.port).toPathKey()
                pair.client =
                    replayClient(
                        clientApi(pair.CountingClientApi(api)),
                        pair.isolated(options),
                        BufferFactory.Default,
                        pair.Socket(End.Client),
                        pair.clock,
                        pair.server.port,
                        1L,
                        LinkClass.Ethernet,
                        standby = standby,
                        sight = sight,
                        ceiling =
                            when (ceiling) {
                                is PathCeiling.Known -> ReceiveCeiling.OfPath(ceiling.payload)
                                is PathCeiling.Unknown -> ReceiveCeiling.OfOptions
                            },
                    )
                pair.clientKey = pair.client.local
                pair.client.parts.start()
                if (start == PairStart.Started) return@recordedBlocking body(pair)
                pair.runUntil {
                    pair.client.connection.end() is EdgeEnd.Open &&
                        pair.client.connection.state.value
                            .isEstablished()
                }
                // The server establishes once the client's last handshake flight arrives, and both acknowledge it.
                pair.runFor(oneWay * 4)
                body(pair)
            } finally {
                // A pair whose client never started has nothing to stop, and the reason it did not start goes out.
                if (pair.started()) pair.stop()
                api.clearThreadVirtualTime()
            }
        }
    }

    /**
     * The client closes and a new one, with [options], takes its place on the link from a port of its own. Its first
     * flight goes out in the next pass; [ReplayClient.offer] says whether it waits for 0-RTT.
     */
    suspend fun reconnect(
        options: QuicOptions,
        wrapApi: (QuicheApi) -> QuicheApi = { it },
    ): ReplayClient {
        val old = client
        old.connection.closeNow(com.ditchoom.socket.quic.QuicError.NoError)
        runUntil { old.connection.end() is EdgeEnd.Ended }
        old.loop.close(Runnable { })
        old.loop.run()
        old.scope.cancel()
        loseInFlight(End.Server)
        loseInFlight(End.Client)
        client =
            replayClient(
                wrapApi(CountingClientApi(api)),
                isolated(options),
                BufferFactory.Default,
                Socket(End.Client),
                clock,
                server.port,
                ++seeds,
                LinkClass.Ethernet,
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

    /** The server's loop runs its stop now, as a restart's first half does; the pair stops it again at its end. */
    fun stopServer() {
        server.loop.close(Runnable { })
        server.loop.run()
    }

    /** The server stops and a new one, with [options], takes its place on the link; the client must reconnect. */
    suspend fun restartServer(options: QuicOptions) {
        stopServer()
        loseInFlight(End.Server)
        loseInFlight(End.Client)
        server = replayServer(api, options, BufferFactory.Default, Socket(End.Server), clock, coreTlsConfig())
        serverKey = InetSocketAddress(LOCALHOST, server.port).toPathKey()
    }

    /** Tickets this pair's clients keep and offer: the pair's own, so none from another test's server on a reused port. */
    private val sessions = QuicSessionMemory()

    /** [options] with the process's default session store made this pair's own; a test's own store stays. */
    fun isolated(options: QuicOptions): QuicOptions =
        if (options.sessionStore === QuicSessionStore.Default) options.copy(sessionStore = QuicSessionStore.InMemory(sessions)) else options

    /** The server's accepted connection: it is offered from a thread of the server's own, so awaited on the wall clock. */
    suspend fun accept(): CoreConnection = withTimeout(10.seconds) { server.accept() }

    private fun started(): Boolean = this::client.isInitialized

    private fun stop() {
        client.connection.closeNow(com.ditchoom.socket.quic.QuicError.NoError)
        client.loop.close(Runnable { })
        client.loop.run()
        server.loop.close(Runnable { })
        server.loop.run()
        client.scope.cancel()
    }
}

private fun com.ditchoom.socket.quic.core.edge.ConnectionPhase.isEstablished(): Boolean =
    this is com.ditchoom.socket.quic.core.edge.ConnectionPhase.Established

/** A [FeedTimer] on a pair's virtual clock: its waits are woken by the pair's runs once the clock reaches them. */
internal class PairTimer(
    private val clock: () -> Nanos,
) : FeedTimer {
    private val sleeping = ArrayList<Pair<Long, CompletableDeferred<Unit>>>()

    /** How many waits ran out: each a wake of the feed or of a test's coroutine. */
    var wakes = 0L
        private set

    override fun now(): Nanos = clock()

    override suspend fun until(at: Nanos) {
        if (at <= now()) return
        val woken = CompletableDeferred<Unit>()
        val sleep = at.value to woken
        sleeping += sleep
        try {
            woken.await()
        } finally {
            sleeping -= sleep
        }
    }

    fun due(): Long = sleeping.minOfOrNull { it.first } ?: Long.MAX_VALUE

    fun wake(now: Nanos) {
        for (sleep in sleeping.toList()) {
            if (sleep.first <= now.value && sleep.second.complete(Unit)) wakes++
        }
    }
}
