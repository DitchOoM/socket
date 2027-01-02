package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.NO_ACTIVE_PATH
import com.ditchoom.quic.quiche.NO_RTT_NANOS
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.QUICHE_ERR_OUT_OF_IDENTIFIERS
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.transport.network.Spread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A client's path machine alone, with no quiche, no socket and no connection: events in, the commands it gives out, in their order. */
class ClientMachineTests {
    private val rig = Rig()

    /** Make before break: the new path is asked beside the old one, carries once it answers, and the old one is left once the loop promoted the socket. */
    @Test
    fun aMoveIsAskedProvenCarriedAndSettled() {
        assertEquals(listOf("open 1"), rig.on(PathEvent.Wanted(OVER)))
        assertEquals(
            listOf("ids AndPushOut", "take 1", "ask 1", "write", "mark Moved", "mark push"),
            rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED)),
        )
        assertEquals(FROM, rig.machine.carrying.key, "the old path carries until the new one answered")
        rig.verdict = PathVerdict.Validated
        assertEquals(
            listOf("carry 1", "promote 1", "replace ids", "write", "write", "mark Migrated", "tell moved", "probe"),
            rig.on(PathEvent.Served),
        )
        rig.verdict = PathVerdict.Undecided
        assertEquals(
            listOf("resend 0", "retire 0", "leave 0", "ids AndPushOut", "write", "probe", "mark push"),
            rig.on(PathEvent.Promoted(FIRST_MOVE)),
        )
        assertEquals(OTHER, rig.machine.carrying.key)
    }

    /** A path without a socket is dark: the next socket carries in the pass it is opened, unproven. */
    @Test
    fun withNoSocketTheNextOneCarriesAtOnce() {
        assertEquals(listOf("open 1", "mark SocketLost"), rig.on(PathEvent.SocketGone(SocketFault.Closed)))
        val done = rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        assertEquals(listOf("ids AndPushOut", "take 1", "ask 1", "carry 1", "resend 0"), done.take(5))
        assertEquals(OTHER, rig.machine.carrying.key)
    }

    /** Before the handshake is confirmed no path but the first may be used (RFC 9000 §9): the first socket's loss is the end. */
    @Test
    fun aSocketLostBeforeTheHandshakeIsConfirmedEndsTheConnection() {
        rig.stage = PathStage.Unconfirmed
        rig.on(PathEvent.SocketGone(SocketFault.Closed))
        assertIs<ConnEnd.SocketFailed>(assertIs<PathOutcome.Ends>(rig.outcome).end)
    }

    /** The word of the system is a hint: whatever it says, nothing is closed, left or ended for it. */
    @Test
    fun noWordOfTheSystemClosesOrEndsAnything() {
        rig.on(PathEvent.Wanted(OVER))
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        for (change in NetworkChange.entries) {
            val done = rig.on(PathEvent.Reported(change))
            assertEquals(
                emptyList(),
                done.filter { it.startsWith("close") || it.startsWith("leave") || it.startsWith("retire") },
                "$change",
            )
            assertEquals(PathOutcome.GoesOn, rig.outcome, "$change")
        }
    }

    /** The answer to an open that was replaced meanwhile changes nothing. */
    @Test
    fun anAnswerToAnAskNobodyAwaitsChangesNothing() {
        rig.on(PathEvent.Wanted(OVER))
        assertEquals(listOf("close 1", "open 2"), rig.on(PathEvent.Wanted(MoveWanted(THIRD, RttPrior.CONFIGURED))))
        assertEquals(emptyList(), rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED)))
        assertEquals(emptyList(), rig.on(PathEvent.NotOpened(FIRST_MOVE, MoveRefusal.Unopened)))
        assertEquals(FROM, rig.machine.carrying.key)
    }

    /** A closing connection moves nowhere: a want, a rebind and a route home give no command. */
    @Test
    fun aClosingConnectionAsksForNoSocket() {
        rig.stage = PathStage.Closing
        assertEquals(emptyList(), rig.on(PathEvent.Wanted(OVER)))
        assertEquals(emptyList(), rig.on(PathEvent.NotAnswering(OVER)))
        assertEquals(emptyList(), rig.on(PathEvent.RouteHome(SocketTicket.FIRST, OVER)))
    }

    /** With no spare id of the peer's the new socket stays open, stranded, and the path is asked again later. */
    @Test
    fun aMoveWithoutAnIdWaitsBesideTheOldPath() {
        rig.on(PathEvent.Wanted(OVER))
        rig.asks = PathAnswer.Refused(QUICHE_ERR_OUT_OF_IDENTIFIERS)
        // The peer is there, so an id can still come.
        rig.machine.arrived(Nanos(rig.now), SocketTicket.FIRST)
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        assertEquals(PathOutcome.GoesOn, rig.outcome)
        assertEquals(FROM, rig.machine.carrying.key)
        rig.asks = PathAnswer.Done
        rig.now += 60_000_000_000L
        assertEquals(listOf("ask 1"), rig.on(PathEvent.Served).filter { it.startsWith("ask") })
    }

    /**
     * A move that has no id yet is tried again: no probe is open, so an id of the client's own that a path it left still holds may be
     * asked back, as when the socket was opened. The peer can have been late to retire then (interop run 52743318367).
     */
    @Test
    fun aMoveWithoutAnIdAsksForALeftPathsIdEachTimeItIsTried() {
        rig.on(PathEvent.Wanted(OVER))
        rig.asks = PathAnswer.Refused(QUICHE_ERR_OUT_OF_IDENTIFIERS)
        rig.machine.arrived(Nanos(rig.now), SocketTicket.FIRST)
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        repeat(2) {
            rig.now += 60_000_000_000L
            rig.machine.arrived(Nanos(rig.now), SocketTicket.FIRST)
            val done = rig.on(PathEvent.Served).filter { it.startsWith("ids") || it.startsWith("ask") || it == "mark push" }
            assertEquals(listOf("ids AndPushOut", "ask 1", "mark push"), done, "try ${it + 1}")
        }
    }

    /** A path whose validation failed keeps its id, which may be the lowest: a try of it asks for none back. */
    @Test
    fun aPathThatFailedIsAskedAgainWithNoIdAskedBack() {
        rig.on(PathEvent.Wanted(OVER))
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        rig.verdict = PathVerdict.Failed
        assertTrue("mark ${PathMark.ProbeFailed}" in rig.on(PathEvent.Served))
        rig.verdict = PathVerdict.Undecided
        rig.now += 60_000_000_000L
        assertEquals(listOf("ids Only", "ask 1"), rig.on(PathEvent.Served).filter { it.startsWith("ids") || it.startsWith("ask") })
    }

    /** A move waits for an id of the peer's and the process is stopped: nobody listened, so the peer is asked and has its whole time again. */
    @Test
    fun aMoveThatWaitsForAnIdIsNotFinalForTheTimeNobodyListened() {
        rig.spares = 0L
        rig.machine.arrived(Nanos(rig.now), SocketTicket.FIRST)
        rig.on(PathEvent.Wanted(OVER))
        rig.now += 10_000_000_000L
        assertEquals(listOf("write", "probe"), rig.on(PathEvent.Unattended))
        rig.on(PathEvent.Served)
        assertEquals(PathOutcome.GoesOn, rig.outcome, "ended for a silence nobody listened to")
        rig.now += 10_000_000_000L
        rig.on(PathEvent.Served)
        assertIs<ConnEnd.NoUsablePath>(assertIs<PathOutcome.Ends>(rig.outcome).end)
    }

    /**
     * The process is stopped for longer than a validation, three times over: nobody asked in that time, so no try has failed. The path is
     * asked again at once, and has its whole time from there.
     */
    @Test
    fun aValidationHasNotFailedForTheTimeNobodyAsked() {
        rig.on(PathEvent.Wanted(OVER))
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        repeat(3) {
            rig.now += 60_000_000_000L
            rig.on(PathEvent.Unattended)
            val done = rig.on(PathEvent.Served)
            assertEquals(
                listOf("ask 1", "mark ${PathMark.Challenged}"),
                done.filter {
                    it.startsWith("ask") || it.startsWith("mark") || it.startsWith("close")
                },
                "stop ${it + 1}: $done",
            )
        }
        // Asked for the whole time of a validation: now it failed.
        val stopped = rig.now
        while ("mark ${PathMark.ProbeFailed}" !in rig.on(PathEvent.Served)) rig.now += STEP
        assertTrue(rig.now - stopped in 3 * PTO - STEP..3 * PTO + STEP, "failed ${rig.now - stopped} ns after the stop")
    }

    /** The same of a path that carries before it is validated: it is not left for the time nobody asked. */
    @Test
    fun aLandingIsNotTakenBackForTheTimeNobodyAsked() {
        var open = FIRST_MOVE
        rig.loop = { if (it is SocketAsk.OpenBeside) open = it.ticket }
        rig.on(PathEvent.SocketGone(SocketFault.Closed))
        rig.on(PathEvent.Wanted(OVER))
        val landed = rig.on(PathEvent.Opened(open, OTHER, RttPrior.CONFIGURED))
        assertTrue("carry ${open.value}" in landed, "$landed")
        rig.now += 60_000_000_000L
        rig.on(PathEvent.Unattended)
        val done = rig.on(PathEvent.Served)
        assertEquals(listOf("ask ${open.value}"), done.filter { it.startsWith("ask") || it.startsWith("carry") }, "$done")
    }

    /** Nor is a socket the loop was asked for given up: the loop had no time to open it. */
    @Test
    fun aSocketAskedForIsAwaitedForItsWholeTimeAfterAStop() {
        rig.on(PathEvent.Wanted(OVER))
        rig.now += 60_000_000_000L
        rig.on(PathEvent.Unattended)
        assertEquals(emptyList(), rig.on(PathEvent.Served).filter { it.startsWith("close") })
        rig.now += 60_000_000_000L
        assertEquals(listOf("close 1"), rig.on(PathEvent.Served).filter { it.startsWith("close") })
    }

    /**
     * A thousand clients lose their server in one instant, and each its socket: they ask for another together at first, and a minute later no two
     * hundredths of them in one tenth of a second. Which moment is whose follows from the connection's name.
     */
    @Test
    fun clientsThatLostOneServerTogetherDoNotGoOnTogether() {
        val asks = (0 until 1_000).map { asksAfterALoss(Spread.ofConnection("client $it")) }
        assertEquals(asks[7], asksAfterALoss(Spread.ofConnection("client 7")), "the name says when")
        val together = asksAfterALoss(AS_MEANT).size - 2
        val most =
            asks
                .groupingBy { it[together] / 100_000_000L }
                .eachCount()
                .values
                .max()
        assertTrue(most < 40, "$most of a thousand asked in one tenth of a second")
    }

    /** When a client whose sockets are all refused asks for one, over a minute. */
    private fun asksAfterALoss(spread: Spread): List<Long> {
        val client = Rig(spread)
        val asked = ArrayList<Long>()
        val open = ArrayDeque<SocketTicket>()
        client.loop = {
            if (it is SocketAsk.OpenBeside) {
                asked += client.now
                open += it.ticket
            }
        }
        val end = client.now + 90_000_000_000L
        client.serve(PathEvent.SocketGone(SocketFault.Closed))
        while (client.now < end) {
            while (open.isNotEmpty()) client.serve(PathEvent.NotOpened(open.removeFirst(), MoveRefusal.Unopened))
            val sink = WakeSink()
            client.machine.offerWake(sink, client.stage, readers = 0)
            client.now = maxOf(client.now, sink.earliest().value)
            client.on(PathEvent.Served)
        }
        return asked
    }

    /** The machine with a quiche that answers as it is told; [loop] hears what is asked of the sockets. */
    internal class Rig(
        spread: Spread = AS_MEANT,
    ) : PathHands,
        PathFacts,
        PathHome {
        private val said = ArrayList<String>()
        var loop: (SocketAsk) -> Unit = { }
        var now = 1_000_000_000L
        var asks: PathAnswer = PathAnswer.Done
        var verdict = PathVerdict.Undecided
        var spares = 4L
        var outcome: PathOutcome = PathOutcome.GoesOn
        override var stage = PathStage.Confirmed
        override val dataHanded = 0L
        override val writesWaiting: Int get() = 0
        override val pings = 0L
        override val readsWaiting = 0
        override val handedUp = 0L
        val machine =
            ClientMachine(
                PathEnd(FROM, SocketTicket.FIRST, RttPrior.CONFIGURED),
                this,
                this,
                PathSilence(this, SilenceRule(Silence.Off, Span(30_000_000_000L), PathNewsCell(), spread)),
                NetworkWatch(Nanos(0L), IdleTimeout.Never),
                spread,
            )

        /** What the machine commands for [event], a nanosecond after the last. */
        fun on(event: PathEvent): List<String> {
            said.clear()
            outcome = machine.on(Nanos(++now), event, this)
            return said.toList()
        }

        /** As the connection does it: [event], and then the serve that follows everything. */
        fun serve(event: PathEvent) {
            if (outcome is PathOutcome.Ends) return
            on(event)
            if (event !is PathEvent.Served && outcome is PathOutcome.GoesOn) on(PathEvent.Served)
        }

        override fun run(command: PathCommand.OfHands): PathAnswer {
            if (command is SocketAsk) loop(command)
            said +=
                when (command) {
                    is PathCommand.Ask -> "ask ${command.end.socket.value}"
                    is PathCommand.Carry -> "carry ${command.end.socket.value}"
                    is PathCommand.Resend -> "resend ${command.end.socket.value}"
                    is PathCommand.Retire -> "retire ${command.end.socket.value}"
                    is PathCommand.Leave -> "leave ${command.end.socket.value}"
                    is PathCommand.HoldSeveral -> "hold several"
                    is PathCommand.Keep -> "keep ${command.end.socket.value}"
                    is PathCommand.SupplyIds -> "ids ${command.name}"
                    is PathCommand.FirstIds -> "first ids"
                    is PathCommand.ReplaceIds -> "replace ids"
                    is PathCommand.IdUnseen -> "id unseen"
                    is PathCommand.Ping -> "ping"
                    is SocketAsk.OpenBeside -> "open ${command.ticket.value}"
                    is SocketAsk.Promote ->
                        when (command.left) {
                            is LeftSocket.ReadOnly -> "promote ${command.ticket.value}"
                            is LeftSocket.Open -> "promote ${command.ticket.value} beside the open one"
                        }
                    is SocketAsk.KeepBeside -> "stay ${command.ticket.value}"
                    is SocketAsk.CloseBeside -> "close ${command.ticket.value}"
                }
            return if (command is PathCommand.Ask) asks else PathAnswer.Done
        }

        override fun take(
            ticket: SocketTicket,
            local: PeerKey,
            prior: RttPrior,
        ): PathEnd {
            said += "take ${ticket.value}"
            return PathEnd(local, ticket, prior)
        }

        override fun run(
            now: Nanos,
            command: PathCommand.OfConnection,
        ) {
            said +=
                when (command) {
                    is PathCommand.Write -> "write"
                    is PathCommand.Probe -> "probe"
                    is PathCommand.Mark -> "mark ${command.mark}"
                    is PathCommand.MarkPush -> "mark push"
                    is PathCommand.MarkReport -> "mark report"
                    is PathCommand.TellFailed -> "tell failed"
                    is PathCommand.TellMoved -> "tell moved"
                    is PathCommand.TellSilent -> "tell silent"
                    is PathCommand.TellAnswering -> "tell answering"
                }
        }

        override fun spareIds() = spares

        override fun openable() = spares

        /** What the ends agreed on, and how quiche says a path stands: one works once it was validated, unless the test says otherwise. */
        var agrees = Agreed.OnePath
        val standings = HashMap<SocketTicket, EndStanding>()
        private val proven = hashSetOf(SocketTicket.FIRST)

        override fun agreed() = agrees

        override fun standing(end: PathEnd) = standings[end.socket] ?: if (end.socket in proven) EndStanding.Works else EndStanding.Unproven

        override fun permission() = PeerMigrationPermission.Permitted

        override fun basePto() = PTO

        override fun cadence(
            now: Nanos,
            pace: Pace,
        ) = Cadence(pace.asked(now, questions()), now + 3 * PTO, PTO, now)

        override fun questions() = Questions(0L, 0L)

        /** As quiche's: a path that was proven before a move takes it is validated already. */
        override fun verdict(end: PathEnd): PathVerdict {
            if (verdict == PathVerdict.Validated) proven += end.socket
            return if (agrees == Agreed.Several && standing(end) == EndStanding.Works) PathVerdict.Validated else verdict
        }

        override fun activeProbes() = ActiveProbes(NO_ACTIVE_PATH)

        override fun activeRttNanos() = NO_RTT_NANOS

        /** What the peer acknowledged so far. */
        var acked = 0L

        override fun ackedBytes() = acked

        override fun nextPacket() = 0L

        override fun answeredTo() = 1L

        override fun peerTerms() = PeerTerms(PeerMigrationPermission.Permitted, Span(0L))
    }

    internal companion object {
        const val PTO = 100_000_000L
        const val STEP = 1_000_000L
        val FROM = PeerKey.v4(4000, 0x7F000001L)
        val OTHER = PeerKey.v4(4001, 0x7F000002L)
        val THIRD = PeerKey.v4(4002, 0x7F000003L)
        val OVER = MoveWanted(OTHER, RttPrior.CONFIGURED)
        val FIRST_MOVE = SocketTicket.FIRST.next()
    }
}
