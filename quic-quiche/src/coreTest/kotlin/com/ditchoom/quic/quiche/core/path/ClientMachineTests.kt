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
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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

    /** The machine with a quiche that answers as it is told; [loop] hears what is asked of the sockets. */
    internal class Rig :
        PathHands,
        PathFacts,
        PathHome {
        private val said = ArrayList<String>()
        var loop: (SocketAsk) -> Unit = { }
        var now = 1_000_000_000L
        var asks: PathAnswer = PathAnswer.Done
        var verdict = PathVerdict.Undecided
        var outcome: PathOutcome = PathOutcome.GoesOn
        override var stage = PathStage.Confirmed
        override val dataHanded = 0L
        override val pings = 0L
        override val readsWaiting = 0
        override val handedUp = 0L
        val machine =
            ClientMachine(
                PathEnd(FROM, SocketTicket.FIRST, RttPrior.CONFIGURED),
                this,
                this,
                PathSilence(this, SilenceRule(Silence.Off, Span(30_000_000_000L), PathNewsCell())),
                NetworkWatch(Nanos(0L), IdleTimeout.Never),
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
                    is PathCommand.SupplyIds -> "ids ${command.name}"
                    is PathCommand.FirstIds -> "first ids"
                    is PathCommand.ReplaceIds -> "replace ids"
                    is PathCommand.IdUnseen -> "id unseen"
                    is PathCommand.Ping -> "ping"
                    is SocketAsk.OpenBeside -> "open ${command.ticket.value}"
                    is SocketAsk.Promote -> "promote ${command.ticket.value}"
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
                }
        }

        override fun spareIds() = 4L

        override fun permission() = PeerMigrationPermission.Permitted

        override fun basePto() = PTO

        override fun cadence(
            now: Nanos,
            pace: Pace,
        ) = Cadence(pace.asked(now, questions()), now + 3 * PTO, PTO)

        override fun questions() = Questions(0L, 0L)

        override fun verdict(end: PathEnd) = verdict

        override fun activeProbes() = ActiveProbes(NO_ACTIVE_PATH)

        override fun activeRttNanos() = NO_RTT_NANOS

        override fun peerTerms() = PeerTerms(PeerMigrationPermission.Permitted, Span(0L))
    }

    internal companion object {
        const val PTO = 100_000_000L
        val FROM = PeerKey.v4(4000, 0x7F000001L)
        val OTHER = PeerKey.v4(4001, 0x7F000002L)
        val THIRD = PeerKey.v4(4002, 0x7F000003L)
        val OVER = MoveWanted(OTHER, RttPrior.CONFIGURED)
        val FIRST_MOVE = SocketTicket.FIRST.next()
    }
}
