package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.notPolledRef
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuichePathEventType
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubPathEvent
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnMemory
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.moveWantedWork
import com.ditchoom.quic.quiche.core.conn.networkWork
import com.ditchoom.quic.quiche.core.conn.rebindWork
import com.ditchoom.quic.quiche.core.conn.reopenWork
import com.ditchoom.quic.quiche.core.conn.staysWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.OwnBatch
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SocketRefs
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.loop.closeBeside
import com.ditchoom.quic.quiche.core.loop.keepBeside
import com.ditchoom.quic.quiche.core.loop.move
import com.ditchoom.quic.quiche.core.loop.promote
import com.ditchoom.quic.quiche.core.loop.rehome
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.path.WantCause
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.loopOver
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testBindFailure
import com.ditchoom.quic.quiche.core.testing.testConn
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.quic.quiche.core.testing.testSessions
import com.ditchoom.quic.quiche.core.testing.unwatchedRest
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.BatchLimits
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
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.transport.network.IntoVpn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The core's own feed, connection and endpoint on one loop without a thread, over a quiche whose handshake and path validations are scripted:
 * a round trip of 60 ms and nothing on a wire. What decides where a socket goes is the core's; it runs one connect after another.
 */
internal class NetworkOrdersRig(
    /** The lane the feeds run on: rigs that share one hear the platform together. */
    private val turns: TurnQueue = TurnQueue(),
    /** Answers a feed's question, made at the turn it is given. */
    private val routeOf: suspend (WalkedDevice, RouteQuestion) -> RouteSource = { device, _ -> device.route() },
) {
    private val scope = CoroutineScope(turns + SupervisorJob())
    private val clock = VirtualClock()
    private val loop = loopOver(FakePoller(), clock, maxDatagrams = 1)
    private val memory = ConnMemory(testLoopMemory(copies = 1, arenaBytes = 4096), leakedMemory(), nativeBytes(255))
    private val batch = SendBatch(nativeBytes(1500), BatchLimits(1, 1500))
    private val sessions = testSessions()

    fun connect(opened: Opened): Came = finish(begin(opened))

    /** The connection's feed is about to run: it runs once a rig of its lane goes on. */
    fun begin(opened: Opened): Run = Run(opened).also { it.start() }

    fun finish(run: Run): Came {
        run.runFor(5.milliseconds)
        run.sayAll(ConnectStep.InTheHandshake)
        run.runFor(55.milliseconds)
        run.arrives { established = true }
        run.runFor(30.milliseconds)
        run.sayAll(ConnectStep.Unconfirmed)
        run.runFor(30.milliseconds)
        run.arrives { withholdConfirmation = false }
        run.runFor(60.milliseconds)
        for (reading in run.opened.later.filter { it.at >= ConnectStep.SoonAfter }) {
            run.runFor(if (reading.at == ConnectStep.SoonAfter) 10.milliseconds else 1.seconds)
            run.opened.device.says(reading.says)
        }
        run.runFor(3.seconds)
        return run.end()
    }

    inner class Run(
        val opened: Opened,
    ) {
        private val device = opened.device
        val api = ValidatingApi()
        private val io = Sockets()
        private val news = PathNewsCell()
        private val cell = CarriedCell(news.wake, Carried(SocketTicket.FIRST, FIRST_KEY, opened.on.networkOrNone()))
        private val conn: Conn =
            testConn(
                api,
                CoreTestRules,
                SendTarget.ConnectedPeer,
                TraceCapture.Off,
                loop,
                SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts),
                clock,
                RecordingSink(),
                ConnCounts(),
                memory = memory,
                ask = ::ask,
                sessions = sessions,
            )
        private var left = false
        private val endpoint =
            Endpoint(
                SocketRefs(notPolledRef()) { notPolledRef() },
                io,
                SendPort(io, loop.port, CallerLanes.None, RecordingWork(), loop.counts, loop.callerCounts),
                Route.Fixed(conn, OwnBatch(batch), cell, unwatchedRest(loop)),
                Runnable { left = true },
            )
        private lateinit var feed: Job

        /** What the feed waits by: the way into a VPN is asked again at a time of its own. */
        private val timer = PairTimer { clock.at }
        private var questions = 0

        private fun ask(asked: SocketAsk) =
            when (asked) {
                is SocketAsk.OpenBeside ->
                    loop.move(endpoint, asked.ticket, asked.wanted.bind, asked.wanted.prior, asked.wanted.network, asked.wanted.pin)
                is SocketAsk.Promote -> loop.promote(endpoint, asked.ticket, asked.left)
                is SocketAsk.KeepBeside -> loop.keepBeside(endpoint, asked.ticket)
                is SocketAsk.CloseBeside -> loop.closeBeside(endpoint, asked.ticket)
            }

        fun start() {
            loop.attach(endpoint)
            conn.start()
            feed =
                scope.feedClient(
                    opened.on,
                    device,
                    Target(),
                    { question -> routeOf(device, question).also { questions++ } },
                    OnMove.Migrate,
                    opened.before,
                    turns,
                    timer,
                ) { host -> peerKeyOf(host, 0) }
        }

        fun sayAll(at: ConnectStep) = opened.later.filter { it.at == at }.forEach { device.says(it.says) }

        /** The peer's datagram says so. */
        fun arrives(what: StubQuicheApi.() -> Unit) {
            api.stub.what()
            conn.submit(Arrival())
        }

        fun runFor(length: Duration) {
            val until = clock.at.value + length.inWholeNanoseconds
            while (true) {
                val due = settle()
                if (clock.at.value >= until) return
                val answer = api.nextEvent()
                clock.at = Nanos(minOf(until, due, minOf(answer, timer.due())).coerceAtLeast(clock.at.value + 1))
                timer.wake(clock.at)
                if (answer <= clock.at.value) conn.submit(Arrival())
            }
        }

        private fun settle(): Long {
            var due = Long.MAX_VALUE
            var quiet = 0
            while (quiet < QUIET_PASSES) {
                due = loop.pass(clock.at).fold({ Long.MAX_VALUE }, { it })
                if (turns.drain()) quiet = 0 else quiet++
            }
            return due
        }

        fun end(): Came {
            check(feed.isActive) { "the feed ended" }
            val came = Came(io.opened, io.promoted, 0, io.spots.getValue(io.carrying), Came.Then.NotAsked, questions)
            feed.cancel()
            conn.endWithLoop(ConnEnd.ByLocal(QuicError.NoError))
            var passes = 0
            while (!left) {
                check(passes++ < 100) { "the endpoint did not leave its loop" }
                clock.at = Nanos(clock.at.value + 1_000_000_000L)
                loop.pass(clock.at)
                turns.drain()
            }
            conn.release(Runnable { })
            check(feed.isCompleted) { "the feed did not end" }
            return came
        }

        /** The feed's asks as a client's parts hand them on. */
        private inner class Target : FeedTarget {
            override val spread = AS_MEANT
            override val around = QUIC_AROUND_VPN
            override val into = IntoVpn.OnceItAnswers
            override val news get() = this@Run.news
            override val carried get() = cell

            override fun network(change: NetworkChange) = conn.submit(networkWork(change))

            override fun migrate(
                bind: PeerKey,
                prior: RttPrior,
                network: NetworkId,
                named: NetworkId,
                need: Need,
            ) = conn.submit(moveWantedWork(MoveWanted(bind, prior, network, named, need = need)))

            override fun rehome(
                ticket: SocketTicket,
                network: NetworkId,
                telling: Telling,
            ) = loop.rehome(endpoint, ticket, network, telling)

            override fun reopen(
                bind: PeerKey,
                prior: RttPrior,
                network: NetworkId,
            ) = conn.submit(reopenWork(MoveWanted(bind, prior, network, network, need = Need.Optional, asked = WantCause.Reopen)))

            override fun stays(
                ticket: SocketTicket,
                bind: PeerKey,
                prior: RttPrior,
                network: NetworkId,
                named: NetworkId,
            ) = conn.submit(staysWork(ticket, MoveWanted(bind, prior, network, named)))

            override fun rebind(
                bind: PeerKey,
                prior: RttPrior,
                network: NetworkId,
                pin: SocketPin,
                next: NextRung,
            ) = conn.submit(rebindWork(MoveWanted(bind, prior, network, pin = pin, next = next)))
        }

        /** The client's sockets: each is where the device was when it was opened. */
        private inner class Sockets : EndpointLinks {
            val spots = hashMapOf<SocketTicket, Spot?>(SocketTicket.FIRST to this@Run.opened.opensAt)
            var carrying = SocketTicket.FIRST
            var opened = 0
            var promoted = 0

            override fun send(batch: SendBatch): BatchSent = BatchSent.All

            override fun sendBesides(batch: SendBatch): Besides = Besides.sentAllBut(carrying)

            override fun receive(
                ticket: SocketTicket,
                into: ReceiveBatch,
            ): ReceiveResult = ReceiveResult.Empty

            override fun probe(): SocketProbe = SocketProbe.Open

            override fun open(
                ticket: SocketTicket,
                bind: PeerKey,
                pin: SocketPin,
            ): Beside {
                val at = device.spotOf(bind) ?: return Beside.Refused(Thrown(testBindFailure("Can't assign requested address")))
                opened++
                spots[ticket] = at
                return Beside.Opened(
                    peerKeyOf(device.literal(at.address), 0).withPort(FIRST_KEY.port + opened),
                )
            }

            override fun carry(
                ticket: SocketTicket,
                left: LeftWrites,
            ) {
                promoted++
                carrying = ticket
            }

            override fun close(): SocketClosed = SocketClosed
        }

        /** The scripted quiche: a path that is probed validates a round trip later, if the device has a network then. */
        inner class ValidatingApi(
            val stub: StubQuicheApi =
                StubQuicheApi().apply {
                    established = false
                    withholdConfirmation = true
                    availableDcids = SPARE_IDS
                },
        ) : QuicheApi by stub {
            private val due = ArrayDeque<Pair<Long, PeerKey>>()

            /** When the next answer arrives. One that arrived and that nobody asks for any more stays where it is. */
            fun nextEvent(): Long = due.firstOrNull { it.first > clock.at.value }?.first ?: Long.MAX_VALUE

            override fun connProbePathWith(
                conn: QuicheConn,
                localAddr: Long,
                localLen: Int,
                peerAddr: Long,
                peerLen: Int,
                initialRttNanos: Long,
            ): ProbeOutcome {
                val local = keyAt(localAddr)
                if (device.spot != null && due.none { it.second == local }) due.addLast(clock.at.value + ROUND_TRIP_NANOS to local)
                return stub.connProbePathWith(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos)
            }

            override fun connPathEventNext(
                conn: QuicheConn,
                localOut: Long,
                localLenOut: Long,
                peerOut: Long,
                peerLenOut: Long,
            ): QuichePathEventType? {
                val next = due.firstOrNull() ?: return null
                if (next.first > clock.at.value) return null
                due.removeFirst()
                stub.pathEvents.addLast(StubPathEvent(QuichePathEventType.Validated, next.second.port, next.second.lo))
                eventsAt = localOut
                return stub.connPathEventNext(conn, localOut, localLenOut, peerOut, peerLenOut)
            }

            /** Where the stub was last told to write an event's address: it keeps that in its own books, not in memory. */
            private var eventsAt = 0L

            private fun keyAt(addr: Long) =
                com.ditchoom.quic.quiche
                    .peerKeyOf(sockAddrFamily(addr), sockAddrPort(addr), 0L, sockAddrV4(addr))

            override fun sockAddrFamily(addr: Long) = 4

            override fun sockAddrPort(addr: Long) =
                when (addr) {
                    0L -> FIRST_KEY.port
                    eventsAt -> stub.sockAddrPort(addr)
                    else -> REAL.sockAddrPort(addr)
                }

            override fun sockAddrV4(addr: Long) =
                when (addr) {
                    0L -> FIRST_KEY.lo
                    eventsAt -> stub.sockAddrV4(addr)
                    else -> REAL.sockAddrV4(addr)
                }
        }
    }

    /** A datagram of the peer's: the connection is served. */
    private class Arrival : ConnWork() {
        override fun run(inside: Inside) = Unit

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        val REAL =
            com.ditchoom.quic.quiche.core.testing
                .platformQuicheApi()
        val FIRST_KEY = PeerKey.v4(50_000, 0x7F000001L)
        const val ROUND_TRIP_NANOS = 60_000_000L
        const val SPARE_IDS = 7L

        /** Passes that found the feed with nothing to do: what one hands the loop, the next one runs. */
        const val QUIET_PASSES = 3
    }
}

/** Runs what is dispatched on it when it is told to, on the thread that tells it. */
internal class TurnQueue : CoroutineDispatcher() {
    private val waiting = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        waiting.addLast(block)
    }

    /** Runs everything that waits, and what that adds; whether there was any. */
    fun drain(): Boolean {
        if (waiting.isEmpty()) return false
        while (true) (waiting.removeFirstOrNull() ?: return true).run()
    }
}
