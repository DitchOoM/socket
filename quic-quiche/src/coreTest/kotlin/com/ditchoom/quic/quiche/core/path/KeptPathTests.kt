package com.ditchoom.quic.quiche.core.path

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.FIRST_MOVE
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.FROM
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.OTHER
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Companion.THIRD
import com.ditchoom.quic.quiche.core.path.ClientMachineTests.Rig
import com.ditchoom.quic.quiche.core.testing.testPin
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.withPort
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a client's machine does with a second path both ends hold open (RFC 10069), with no quiche and no socket. */
class KeptPathTests {
    private val rig = Rig().also { it.agrees = Agreed.Several }

    /** The path a move left while it answered stays open; going back takes it, and asks neither a socket nor a question. */
    @Test
    fun aPathLeftWhileItAnsweredIsGoneBackToWithoutAQuestion() {
        established()
        goesToCellular()
        assertEquals(SocketTicket.FIRST, rig.machine.spare.socket)
        val back = rig.on(PathEvent.Wanted(HOME)) + rig.on(PathEvent.Served)
        assertEquals(emptyList(), back.filter { it.startsWith("open") || it.startsWith("ask") }, "$back")
        assertEquals(
            listOf("carry 0", "keep 1", "promote 0 beside the open one"),
            back.filter {
                it.startsWith("carry") ||
                    it.startsWith("keep") ||
                    it.startsWith("promote")
            },
        )
        rig.on(PathEvent.Promoted(SocketTicket.FIRST))
        assertEquals(FROM, rig.machine.carrying.key)
        assertEquals(OTHER, rig.machine.spare.key)
    }

    /** Opened ahead, it carries nothing until it is wanted, and then at once. */
    @Test
    fun aPathOpenedAheadIsKeptAndTakenOnceItIsWanted() {
        established()
        opensAhead()
        assertEquals(FROM, rig.machine.carrying.key)
        assertEquals(OTHER, rig.machine.spare.key)
        val went = rig.on(PathEvent.Wanted(CELLULAR)) + rig.on(PathEvent.Served)
        assertEquals(emptyList(), went.filter { it.startsWith("open") || it.startsWith("ask") }, "$went")
        assertEquals("carry 1", went.first { it.startsWith("carry") })
    }

    /** The carrying socket is gone: the kept path carries in that very event, and the path it left is not kept. */
    @Test
    fun aLostSocketIsReplacedByTheKeptPathAtOnce() {
        established()
        opensAhead()
        val done = rig.on(PathEvent.SocketGone(SocketFault.Closed))
        assertEquals("carry 1", done.first { it.startsWith("carry") }, "$done")
        assertEquals(OTHER, rig.machine.carrying.key)
        val settled = rig.on(PathEvent.Served) + rig.on(PathEvent.Promoted(FIRST_MOVE))
        assertEquals(listOf("promote 1", "retire 0"), settled.filter { it.startsWith("promote") || it.startsWith("retire") })
        assertEquals(rig.machine.carrying, rig.machine.spare, "a lost socket's path was kept")
    }

    /** A kept path that is silent is worth nothing: it is given up, and the network is asked anew. */
    @Test
    fun aSilentKeptPathIsOpenedAnew() {
        established()
        opensAhead()
        rig.standings[FIRST_MOVE] = EndStanding.Silent
        assertEquals(
            listOf("retire 1", "close 1", "leave 1", "open 2"),
            rig.on(PathEvent.Wanted(CELLULAR)),
        )
    }

    /** A path left because it had stopped answering is not kept: what it proved, it proved before the stop. */
    @Test
    fun aPathThatWasSilentWhenItWasLeftIsAbandoned() {
        established()
        rig.standings[SocketTicket.FIRST] = EndStanding.Silent
        goesToCellular()
        assertEquals(rig.machine.carrying, rig.machine.spare)
    }

    /** The peer abandons the kept path: its socket is closed, and another is opened ahead when its time comes, not at once and for ever. */
    @Test
    fun aKeptPathThePeerAbandonedIsOpenedAgainLater() {
        established()
        opensAhead()
        rig.standings[FIRST_MOVE] = EndStanding.Gone
        assertEquals(
            listOf("retire 1", "close 1", "leave 1"),
            rig.on(PathEvent.Served).filter {
                it.last().isDigit() &&
                    !it.startsWith("ids")
            },
        )
        assertEquals(FROM, rig.machine.carrying.key)
        rig.now += 2 * SECOND
        assertEquals(listOf("open 2"), rig.on(PathEvent.Served).filter { it.startsWith("open") })
    }

    /** The peer abandons the path that carries: the kept one is there, and carries. */
    @Test
    fun theKeptPathCarriesOnceThePeerAbandonedTheOther() {
        established()
        opensAhead()
        rig.standings[SocketTicket.FIRST] = EndStanding.Gone
        rig.verdict = PathVerdict.Validated
        val done = rig.on(PathEvent.Served)
        assertEquals("carry 1", done.first { it.startsWith("carry") }, "$done")
        assertEquals(OTHER, rig.machine.carrying.key)
    }

    /** A move to a third place gives the kept path up first: never more than two sockets are written. */
    @Test
    fun aMoveElsewhereLetsTheKeptPathGoFirst() {
        established()
        opensAhead()
        assertEquals(
            listOf("retire 1", "close 1", "leave 1", "open 2"),
            rig.on(PathEvent.Wanted(MoveWanted(THIRD, RttPrior.CONFIGURED))),
        )
    }

    /** The caller lets the standby link go: no path there is kept, and none is opened again. */
    @Test
    fun aNetworkGivenBackKeepsNoPath() {
        established()
        opensAhead()
        assertEquals(listOf("retire 1", "close 1", "leave 1"), rig.on(PathEvent.StandbyLetGo).filter { it.last() == '1' })
        rig.now += 100 * SECOND
        assertEquals(emptyList(), rig.on(PathEvent.Served).filter { it.startsWith("open") })
    }

    /** Without the agreement nothing is kept and nothing is opened ahead. */
    @Test
    fun withOnePathNothingIsKept() {
        rig.agrees = Agreed.OnePath
        assertEquals(listOf("first ids"), rig.on(PathEvent.Established))
        assertEquals(emptyList(), rig.on(PathEvent.Ahead(AHEAD)) + rig.on(PathEvent.Served).filter { it.startsWith("open") })
        goesToCellular()
        assertEquals(rig.machine.carrying, rig.machine.spare)
    }

    private fun established() = assertEquals(listOf("first ids", "hold several"), rig.on(PathEvent.Established))

    private fun goesToCellular() {
        rig.on(PathEvent.Wanted(CELLULAR))
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        proven()
        rig.on(PathEvent.Promoted(FIRST_MOVE))
        assertEquals(OTHER, rig.machine.carrying.key)
    }

    private fun opensAhead() {
        rig.on(PathEvent.Ahead(AHEAD))
        assertEquals(listOf("open 1"), rig.on(PathEvent.Served).filter { it.startsWith("open") })
        rig.on(PathEvent.Opened(FIRST_MOVE, OTHER, RttPrior.CONFIGURED))
        val kept = proven()
        assertEquals(listOf("keep 1", "stay 1"), kept.filter { it.startsWith("keep") || it.startsWith("stay") }, "$kept")
        assertEquals(emptyList(), kept.filter { it.startsWith("carry") })
    }

    private fun proven(): List<String> {
        rig.verdict = PathVerdict.Validated
        return rig.on(PathEvent.Served)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        val PIN = SocketPin.Network(NetworkId.Link(NetworkKind.Cellular, 2L), testPin())
        val CELLULAR = MoveWanted(THIRD.withPort(0), RttPrior.CONFIGURED, PIN.id, pin = PIN)
        val AHEAD = MoveWanted(THIRD.withPort(0), RttPrior.CONFIGURED, PIN.id, pin = PIN, need = Need.Ahead)
        val HOME = MoveWanted(FROM.withPort(0), RttPrior.CONFIGURED)
    }
}
