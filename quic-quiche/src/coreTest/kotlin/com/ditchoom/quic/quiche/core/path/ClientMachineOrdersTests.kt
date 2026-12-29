@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.OTHER
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.OVER
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.PTO
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.THIRD
import com.ditchoom.quic.quiche.core.testing.testPin
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.EventSource
import com.ditchoom.sansio.testkit.orders.OrdersRun
import com.ditchoom.sansio.testkit.orders.ReadyEvent
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test

/**
 * A client's path machine in every order of what the route, the system, the peer and its loop do to it. The loop is a model of the real
 * one: it does what it was asked in the order it was asked, whenever it comes to it, and says so.
 */
class ClientMachineOrdersTests {
    /** The loop's sockets, by what it was asked and by nothing the machine holds. */
    private class LoopModel(
        private val rig: ClientMachineTests.Rig,
    ) : EventSource {
        private val asked = ArrayDeque<SocketAsk>()
        var carrying = SocketTicket.FIRST
            private set

        /** The socket a move holds open beside the carrying one, or that one. */
        var second = SocketTicket.FIRST
            private set

        /** The socket of the path kept open beside the carrying one, or that one. */
        var kept = SocketTicket.FIRST
            private set
        val open = hashSetOf(SocketTicket.FIRST)
        val isAsked: Boolean get() = asked.isNotEmpty()
        val opensNext: Boolean get() = asked.firstOrNull() is SocketAsk.OpenBeside
        var fault = ""

        init {
            rig.loop = { asked.addLast(it) }
        }

        override fun ready(): List<ReadyEvent> {
            val next = asked.firstOrNull() ?: return emptyList()
            val name =
                when (next) {
                    is SocketAsk.OpenBeside -> "the loop opens socket ${next.ticket.value}"
                    is SocketAsk.Promote -> "the loop writes to socket ${next.ticket.value}"
                    is SocketAsk.KeepBeside -> "the loop keeps socket ${next.ticket.value}"
                    is SocketAsk.CloseBeside -> "the loop closes socket ${next.ticket.value}"
                }
            return listOf(ReadyEvent(name) { does(asked.removeFirst()) })
        }

        private fun does(ask: SocketAsk) {
            when (ask) {
                is SocketAsk.OpenBeside -> {
                    // A further move takes the slot of whatever stands beside the carrying socket.
                    if (kept != carrying) fault = "a third socket is asked beside the one kept"
                    open.retainAll(setOf(carrying))
                    open += ask.ticket
                    second = ask.ticket
                    rig.serve(PathEvent.Opened(ask.ticket, ask.wanted.bind, RttPrior.CONFIGURED))
                }
                is SocketAsk.Promote -> {
                    if (ask.ticket !in open) fault = "socket ${ask.ticket.value} is to carry and is not open"
                    kept =
                        when (ask.left) {
                            is LeftSocket.ReadOnly -> ask.ticket
                            is LeftSocket.Open -> carrying
                        }
                    carrying = ask.ticket
                    second = ask.ticket
                    rig.serve(PathEvent.Promoted(ask.ticket))
                }
                is SocketAsk.KeepBeside -> {
                    if (ask.ticket !in open) fault = "socket ${ask.ticket.value} is to stay and is not open"
                    kept = ask.ticket
                    second = carrying
                }
                is SocketAsk.CloseBeside -> {
                    if (ask.ticket == carrying) fault = "the socket that carries is to be closed"
                    open -= ask.ticket
                    if (kept == ask.ticket) kept = carrying
                    if (second == ask.ticket) second = carrying
                }
            }
        }

        fun refuses() {
            val ask = asked.removeFirst() as SocketAsk.OpenBeside
            rig.serve(PathEvent.NotOpened(ask.ticket, MoveRefusal.Unopened))
        }
    }

    private fun world(agrees: Agreed): World.() -> Unit =
        {
            val rig = ClientMachineTests.Rig()
            rig.agrees = agrees
            val loop = LoopModel(rig)
            rig.serve(PathEvent.Established)
            var lost = false
            var heardAt = 0L
            events(loop)

            fun hears() {
                heardAt = ++rig.now
                rig.machine.arrived(Nanos(rig.now), rig.machine.carrying.socket)
                rig.machine.network.heard(Nanos(rig.now))
                rig.serve(PathEvent.Served)
            }
            comes("the route leaves from elsewhere") { rig.serve(PathEvent.Wanted(OVER)) }
            may("the route leaves from a third place") { rig.serve(PathEvent.Wanted(MoveWanted(THIRD, RttPrior.CONFIGURED))) }
            may("the route is back") { rig.serve(PathEvent.RouteHome(SocketTicket.FIRST, HOME)) }
            may("the system says the network is gone") { rig.serve(PathEvent.Reported(NetworkChange.Gone)) }
            may("the system refuses a socket", whenever = { loop.opensNext }) { loop.refuses() }
            may("the new path answers", whenever = { rig.machine.apart() }) {
                rig.verdict = PathVerdict.Validated
                rig.serve(PathEvent.Served)
                rig.verdict = PathVerdict.Undecided
            }
            may("the peer is heard") { hears() }
            if (agrees == Agreed.Several) {
                may("a path on the other network is to be ready") { rig.serve(PathEvent.Ahead(AHEAD)) }
                may("the path answers late and the other network is asked") { rig.serve(PathEvent.Wanted(OTHER_NETWORK)) }
                may("the peer abandons the path that is kept", whenever = { rig.machine.spare !== rig.machine.carrying }) {
                    rig.standings[rig.machine.spare.socket] = EndStanding.Gone
                    rig.serve(PathEvent.Served)
                }
                may("the peer abandons the path that carries", whenever = { rig.machine.spare !== rig.machine.carrying }) {
                    rig.standings[rig.machine.carrying.socket] = EndStanding.Gone
                    rig.serve(PathEvent.Served)
                }
            }
            may("the carrying socket fails") {
                lost = true
                rig.serve(PathEvent.SocketGone(SocketFault.Closed))
            }
            may("time passes") {
                rig.now += 4 * PTO
                rig.serve(PathEvent.Served)
            }

            always("no socket is asked for what it cannot do") { loop.fault.isEmpty() || throw AssertionError(loop.fault) }
            always("only a lost socket ends the connection") { lost || rig.outcome is PathOutcome.GoesOn }
            // What was asked of the loop is on its way until it did it: the loop is another owner, and hears by message.
            oneFact("a move is open", onItsWay = { loop.isAsked || rig.outcome is PathOutcome.Ends }) {
                holder("the path machine") { rig.machine.second.socket != rig.machine.carrying.socket }
                holder("the loop") { loop.second != loop.carrying }
            }
            oneFact("the sockets in use", onItsWay = { loop.isAsked || rig.outcome is PathOutcome.Ends }) {
                holder("the path machine") { inUse(rig.machine.carrying.socket, rig.machine.second.socket) }
                holder("the loop") { inUse(loop.carrying, loop.second) }
            }
            oneFact("the path kept beside the one that carries", onItsWay = { loop.isAsked || rig.outcome is PathOutcome.Ends }) {
                holder("the path machine") { beside(rig.machine.carrying.socket, rig.machine.spare.socket) }
                holder("the loop") { beside(loop.carrying, loop.kept) }
            }
            // With the old path dark the new one is sent on at once, and the loop has it carry only once its path is proven.
            val unproven = { rig.machine.address() == PeerAddress.Unvalidated }
            oneFact("the socket that carries", onItsWay = { loop.isAsked || unproven() || rig.outcome is PathOutcome.Ends }) {
                holder("the path machine") { rig.machine.carrying.socket }
                holder("the loop") { loop.carrying }
            }
            oneFact("when the peer was last heard") {
                holder("the socket") { heardAt }
                holder("the network watch") { rig.now - rig.machine.network.quietNanos(Nanos(rig.now)) }
            }
        }

    internal fun every(
        effort: Effort,
        agrees: Agreed = Agreed.OnePath,
    ): OrdersRun = everyOrder(effort, world(agrees)).also { println(it) }

    /** The same where both ends hold several paths: one is kept beside the one that carries, opened ahead, taken, lost and abandoned. */
    @Test
    fun noOrderOfAKeptPathLeavesTheMachineAndItsLoopWithTwoViews() =
        every(Effort.Default.withRuns(1_000).withSamples(200), Agreed.Several).assertOneView()

    @Test
    fun noOrderLeavesTheMachineAndItsLoopWithTwoViews() = every(Effort.Default.withRuns(1_000).withSamples(200)).assertOneView()

    private companion object {
        /** The socket [kept] beside [carrying], or none. */
        fun beside(
            carrying: SocketTicket,
            kept: SocketTicket,
        ): String = if (kept == carrying) "none" else "socket ${kept.value}"

        fun inUse(
            one: SocketTicket,
            other: SocketTicket,
        ): List<Int> = listOf(one.value, other.value).sorted()

        val CELLULAR = SocketPin.Network(NetworkId.Link(NetworkKind.Cellular, 2L), testPin())
        val OTHER_NETWORK = MoveWanted(OTHER, RttPrior.CONFIGURED, CELLULAR.id, pin = CELLULAR)
        val AHEAD = MoveWanted(OTHER, RttPrior.CONFIGURED, CELLULAR.id, pin = CELLULAR, need = Need.Ahead)
        val HOME = MoveWanted(OTHER.withPort(0), RttPrior.CONFIGURED)
    }
}
