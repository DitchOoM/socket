package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.QuicPathStats
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.closeBeside
import com.ditchoom.quic.quiche.core.loop.keepBeside
import com.ditchoom.quic.quiche.core.loop.move
import com.ditchoom.quic.quiche.core.loop.promote
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.link.BesideLink
import com.ditchoom.quic.quiche.link.BoundLink
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.sansio.LinkInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client whose carrying socket refuses every datagram (an iPhone's Network.framework connection holding its sends while
 * the cellular path waits: the send gate is Full, for a minute and more) and whose path is silent. What the silence ladder
 * does meanwhile, on virtual time and a scripted quiche, over the endpoint's own [HeldLinks] and loop: only the sockets under the links are fakes.
 */
class FullCarryingSocketTests {
    /** The new socket's probe, written after a datagram of the carrying socket that is refused, is still sent from its own socket. */
    @Test
    fun aProbeForTheNewSocketLeavesWhileTheCarryingSocketRefusesEverything() {
        val f = Rig()
        f.silentWithAMoveOpen()
        f.carrying.full = true
        f.write(carrying = 1, probes = 1)
        assertEquals(GateState.Full, f.rig.socket.room(), "precondition: the carrying socket refused")
        assertEquals(
            listOf(PROBE),
            f.beside.single().sent,
            "the probe for the new socket stayed behind a datagram the carrying socket refused",
        )
    }

    /** The same, with the connection's probes and pings already filling the batch with what the carrying socket refused. */
    @Test
    fun aProbeForTheNewSocketIsWrittenWhileTheBatchHoldsWhatTheCarryingSocketRefused() {
        val f = Rig()
        f.silentWithAMoveOpen()
        f.carrying.full = true
        f.write(carrying = LIMIT, probes = 0)
        f.write(carrying = 0, probes = 1)
        f.runFor(2.seconds)
        assertEquals(0, f.api.connSendQueue.size, "the probe for the new socket was never written: the batch was full of refused datagrams")
        assertEquals(listOf(PROBE), f.beside.single().sent, "the probe was written but did not leave")
    }

    /** And with more for the carrying socket in front of it in quiche: the other path's probe does not wait for that either. */
    @Test
    fun aProbeForTheNewSocketIsWrittenAheadOfWhatQuicheHasForTheFullOne() {
        val f = Rig()
        f.silentWithAMoveOpen()
        f.carrying.full = true
        f.write(carrying = LIMIT * 2, probes = 1)
        assertEquals(listOf(PROBE), f.beside.single().sent, "the probe stayed in quiche behind what it has for the full socket")
        assertEquals(LIMIT, f.api.connSendQueue.size, "quiche was asked for more than one batch for a socket that is full")
    }

    /**
     * The connection is woken for quiche's timer while the carrying socket refuses everything, so a probe timeout is not waited for in
     * vain: the pass asks for a wake within the timer's 100 ms, as it does with the socket free.
     */
    @Test
    fun theConnectionAsksToBeWokenForItsTimerWhileTheCarryingSocketRefusesEverything() {
        val free = Rig()
        free.silentWithAMoveOpen()
        free.api.connTimeout = TICK.milliseconds
        free.work(TakeATurn())
        val freeWake = free.wakeIn()
        assertTrue(
            freeWake <= TICK_NANOS * 2,
            "precondition: a free socket's connection is woken for the timer; next wake in ${freeWake.nanoseconds}",
        )

        val f = Rig()
        f.silentWithAMoveOpen()
        f.carrying.full = true
        f.write(carrying = LIMIT, probes = 0)
        f.api.connTimeout = TICK.milliseconds
        f.work(TakeATurn())
        val wake = f.wakeIn()
        assertTrue(
            wake <= TICK_NANOS * 2,
            "the connection asked no wake for quiche's 100 ms timer while the carrying socket refused: next wake in " +
                if (wake == Long.MAX_VALUE) "never" else "${wake.nanoseconds}",
        )
    }

    /** The ladder asks for a socket however the carrying one stands (green by design: the asks are not sends). */
    @Test
    fun theLadderStillOpensASocketWhileTheCarryingSocketIsFull() {
        val f = Rig()
        f.goSilent()
        f.carrying.full = true
        f.rebind()
        assertEquals(1, f.opens(), "no socket was asked for a silent path while the carrying socket refused")
    }

    /**
     * A first new socket is full too, and a second: what they refuse is lost, as on a network that drops it, and holds up nothing. The third
     * one's probe leaves, whatever the carrying socket, which stays full throughout.
     */
    @Test
    fun aThirdNewSocketsProbeLeavesAfterTwoThatRefusedWhileTheCarryingSocketIsFull() {
        val f = Rig()
        f.goSilent()
        f.carrying.full = true
        f.nextIsFull = true
        f.rebind()
        f.write(carrying = 1, probes = 1)
        f.loseTheNewest()
        f.runFor(2.seconds)
        assertEquals(2, f.opens(), "the ladder did not ask a second socket: ${f.openTimes()}")
        f.write(carrying = 1, probes = 1)
        f.nextIsFull = false
        f.loseTheNewest()
        f.runFor(5.seconds)
        assertEquals(3, f.opens(), "the ladder did not ask a third socket: ${f.openTimes()}")
        f.write(carrying = 1, probes = 1)
        assertEquals(listOf(emptyList(), emptyList(), listOf(PROBE)), f.beside.map { it.sent.toList() }, "what each new socket sent")
    }

    /** The control of the tests above: with the carrying socket free, every datagram leaves. */
    @Test
    fun withTheCarryingSocketFreeTheProbeAndTheCarryingDatagramsLeave() {
        val f = Rig()
        f.silentWithAMoveOpen()
        f.write(carrying = 2, probes = 1)
        assertEquals(listOf(PROBE), f.beside.single().sent)
        assertEquals(listOf(DATAGRAM, DATAGRAM), f.carrying.sent)
        assertEquals(GateState.Open, f.rig.socket.room())
    }

    /** What the carrying socket refused leaves first, in the order quiche wrote it, and only then is quiche asked for more from it. */
    @Test
    fun whatTheFullSocketRefusedLeavesBeforeWhatQuicheWritesNext() {
        val f = Rig()
        f.carrying.full = true
        f.writeLengths(101, 102, 103)
        f.writeLengths(104, 105)
        assertEquals(2, f.api.connSendQueue.size, "quiche was asked for datagrams the full socket has no room for")
        f.carrying.full = false
        f.runFor(1.seconds)
        assertEquals(listOf(101, 102, 103, 104, 105), f.carrying.sent)
    }

    /**
     * Through a silence, each expiry of quiche's timer makes it write anew what nobody answered: what waited until then is dropped, so a socket that
     * has room again sends nothing written before the last expiry, whose round trip would be the length of the silence.
     */
    @Test
    fun aSilentPathsOldDatagramsGiveWayToWhatQuichesTimerWritesAnew() {
        val f = Rig()
        f.goSilent()
        f.carrying.full = true
        f.writeLengths(101, 102)
        repeat(3) { expiry ->
            f.queue(200 + expiry)
            f.expire()
        }
        assertEquals(0, f.api.connSendQueue.size, "quiche was not asked for what its timer made it owe")
        f.carrying.full = false
        f.runFor(1.seconds)
        assertEquals(listOf(202), f.carrying.sent, "a datagram written before quiche's last expiry left")
    }

    /** Without a silence nothing is dropped for its age: quiche's timer running is no sign that what waits for room is stale. */
    @Test
    fun aTimerExpiryOnAPathThatIsNotSilentDropsNothing() {
        val f = Rig()
        f.carrying.full = true
        f.writeLengths(101, 102)
        f.queue(103)
        f.expire()
        f.carrying.full = false
        f.runFor(1.seconds)
        assertEquals(listOf(101, 102, 103), f.carrying.sent)
    }

    /** A batch that fills again right after a refused one went out is not the last: all quiche has leaves. */
    @Test
    fun moreThanABatchLeavesOnceTheSocketHasRoomAgain() {
        val f = Rig()
        f.carrying.full = true
        f.writeLengths(101)
        val more = IntArray(LIMIT * 2 + 1) { 110 + it }
        f.writeLengths(*more)
        f.carrying.full = false
        f.runFor(1.seconds)
        assertEquals(listOf(101) + more.toList(), f.carrying.sent)
    }

    /** A network's socket: [full] refuses as a full kernel buffer or a waiting Network.framework connection does. */
    @OptIn(InternalIoApi::class)
    private class Link : DatagramLink {
        var full = false
        val sent = ArrayList<Int>()

        override val capability = LinkCapability(SendBatching.Multi(LIMIT), ReceiveBatching.Multi(LIMIT))
        override val info = LinkInfo.Nothing
        override val waits: LinkWaits = LinkWaits.Readiness(-1)

        override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(1472)

        override fun receive(into: ReceiveRecords): ReceiveResult = ReceiveResult.Empty

        override fun send(records: SendRecords): SendResult {
            if (full) {
                records.settle(0, RecordOutcome.WouldBlock)
                return SendResult.Took(0)
            }
            for (i in 0 until records.count) {
                sent += records.length(i)
                records.settle(i, RecordOutcome.Sent)
            }
            return SendResult.Took(records.count)
        }

        override fun forget(peer: PeerKey) = Unit

        override fun close(): LinkClosed = LinkClosed.Closed
    }

    /** A connection over the real links of an endpoint, whose sockets are [Link]s, and the real loop that opens and closes them. */
    private class Rig {
        val api = StubQuicheApi().apply { availableDcids = SPARE_IDS }
        val carrying = Link()

        /** The sockets opened beside the carrying one, in order, and whether the next one opened is full. */
        val beside = ArrayList<Link>()
        var nextIsFull = false
        private val asked = ArrayList<SocketAsk.OpenBeside>()
        private val askedAt = ArrayList<Long>()
        private val cell = PathNewsCell()
        private val links =
            HeldLinks(
                BoundLink(carrying, PeerKey.v4(50_000, 0x7F000001L)),
                LinkLedger(),
                { SocketProbe.Open },
                besides = { _, _ ->
                    val link = Link().also { it.full = nextIsFull }
                    beside += link
                    BesideLink.Made(BoundLink(link, OTHER), OTHER)
                },
            )
        val rig: ConnRig =
            ConnRig(
                Addresses(api),
                io = links,
                maxDatagrams = LIMIT,
                silence = SilenceRule(Silence.On, Span(30 * SECOND), cell, AS_MEANT),
                ask = ::ask,
            )
        var now = START
        private var probes = 0L

        init {
            api.pathStats = listOf(stats(0L))
            api.connTimeout = TICK.milliseconds
            rig.pass(now)
        }

        private fun ask(ask: SocketAsk) =
            when (ask) {
                is SocketAsk.OpenBeside -> {
                    asked += ask
                    askedAt += now
                    rig.loop.move(rig.endpoint, ask.ticket, ask.wanted.bind, ask.wanted.prior, ask.wanted.network, ask.wanted.pin)
                }
                is SocketAsk.Promote -> rig.loop.promote(rig.endpoint, ask.ticket, ask.left)
                is SocketAsk.KeepBeside -> rig.loop.keepBeside(rig.endpoint, ask.ticket)
                is SocketAsk.CloseBeside -> rig.loop.closeBeside(rig.endpoint, ask.ticket)
            }

        fun news(): PathNews = cell.read()

        fun opens(): Int = asked.size

        fun openTimes(): List<Long> = askedAt

        /** How long from now the loop says it must next run without input: [Long.MAX_VALUE] when it says never. */
        fun wakeIn(): Long = rig.pass(now).fold({ Long.MAX_VALUE }, { it - now })

        /** quiche's PTO expires every [TICK] unanswered until the watch declares the path silent. */
        fun goSilent() {
            var ticks = 0
            api.connTimeout = Duration.ZERO
            work(TakeATurn())
            while (news() != PathNews.Silent && ticks++ < SILENCE_TICKS) {
                api.pathStats = listOf(stats(++probes))
                api.connTimeout = Duration.ZERO
                passAt(now + TICK_NANOS)
            }
            api.connTimeout = null
            passAt(now + 1)
            assertEquals(PathNews.Silent, news(), "the rig's path never went silent")
        }

        /** quiche's timer expires once more. */
        fun expire() {
            api.connTimeout = Duration.ZERO
            work(TakeATurn())
            passAt(now + TICK_NANOS)
            api.connTimeout = null
            passAt(now + 1)
        }

        /** The silent path asks a fresh port, and the loop opens its socket. */
        fun rebind() {
            work(rebindWork(MoveWanted(PORT_ZERO, RttPrior.CONFIGURED)))
            passAt(now + 1)
        }

        /** The newest socket beside the carrying one failed. */
        fun loseTheNewest() = work(besideLostWork(asked.last().ticket))

        fun silentWithAMoveOpen() {
            goSilent()
            rebind()
            assertEquals(1, beside.size, "precondition: the loop opened a socket beside the carrying one")
        }

        /** quiche has datagrams of these [lengths] for the carrying socket, and the connection a turn to write them. */
        fun writeLengths(vararg lengths: Int) {
            lengths.forEach(::queue)
            work(TakeATurn())
            passAt(now + 1)
        }

        fun queue(length: Int) {
            api.connSendQueue.addLast(length)
            api.sendInfoFromAddrQueue.addLast(CARRYING_ADDRESS)
        }

        /** quiche writes [carrying] datagrams from the carrying socket's address, then [probes] from the new socket's, at the next turn. */
        fun write(
            carrying: Int,
            probes: Int,
        ) {
            repeat(carrying) { queue(DATAGRAM) }
            repeat(probes) {
                api.connSendQueue.addLast(PROBE)
                api.sendInfoFromAddrQueue.addLast(SECOND_ADDRESS)
            }
            work(TakeATurn())
            runFor(1.seconds)
        }

        fun runFor(span: Duration) {
            val end = now + span.inWholeNanoseconds
            var passes = 0
            while (true) {
                val due = rig.pass(now).fold({ Long.MAX_VALUE }, { it })
                if (due > end) break
                if (++passes > MOST_PASSES) throw AssertionError("the connection asked for $passes wakes in $span, the last at once")
                passAt(maxOf(due, now + 1))
            }
            passAt(end)
        }

        fun passAt(at: Long) {
            now = at
            rig.pass(at)
        }

        fun work(work: ConnWork) {
            rig.conn.submit(work)
            passAt(now + 1)
        }
    }

    /**
     * How quiche's sockaddrs read: the carrying path's address ([CARRYING_ADDRESS], and the rig's own, 0) is of no family, any other is
     * `127.0.0.2:0`, which is where the socket the connection opens beside it is bound.
     */
    private class Addresses(
        private val inner: StubQuicheApi,
    ) : QuicheApi by inner {
        private fun carrying(addr: Long) = addr == 0L || addr == CARRYING_ADDRESS

        override fun connSendFrom(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            fromAddr: Long,
            fromLen: Int,
            sendInfo: QuicheSendInfo,
        ): Int = inner.connSendFrom(conn, buf, bufLen, if (carrying(fromAddr)) CARRYING_ADDRESS else SECOND_ADDRESS, fromLen, sendInfo)

        override fun sockAddrFamily(addr: Long) = if (carrying(addr)) 0 else 4

        override fun sockAddrPort(addr: Long) = 0

        override fun sockAddrV4(addr: Long) = if (carrying(addr)) 0L else 0x7F000002L
    }

    private class TakeATurn : ConnWork() {
        override fun run(inside: Inside) = Unit

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val START = SECOND
        const val SPARE_IDS = 4L
        const val SILENCE_TICKS = 100
        const val MOST_PASSES = 10_000
        const val LIMIT = 8
        const val DATAGRAM = 100
        const val PROBE = 90
        const val TICK = 100
        const val TICK_NANOS = 100_000_000L
        const val CARRYING_ADDRESS = 0x1000L
        const val SECOND_ADDRESS = 0x2000L
        val PORT_ZERO = PeerKey.v4(0, 0x7F000001L)
        val OTHER = PeerKey.v4(0, 0x7F000002L)

        fun stats(probes: Long) =
            QuicPathStats(
                local = PeerKey.Unknown,
                remote = PeerKey.Unknown,
                validationState = 0,
                active = true,
                recv = 0,
                sent = 0,
                lost = 0,
                retrans = 0,
                totalPtoCount = probes,
                rtt = Duration.ZERO,
                minRtt = Duration.ZERO,
                maxRtt = Duration.ZERO,
                rttvar = Duration.ZERO,
                cwnd = 0,
                sentBytes = 0,
                recvBytes = 0,
                lostBytes = 0,
                streamRetransBytes = 0,
                pmtu = 0,
                deliveryRate = 0,
            )
    }
}
