package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.path.WantCause
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.decodePeerKey
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A client's socket wanted elsewhere before its handshake is confirmed (RFC 9000 §9) is held, and asked once, when the
 * handshake is confirmed: the latest want in place of earlier ones, none once the route came back to the socket's own
 * address or the connection is closing, and an optional want never, but for one onto another network under the same address. A peer that forbade migration is answered as at
 * any time. On a [ConnRig] over [StubQuicheApi], established with its confirmation withheld and spare ids in hand;
 * virtual time.
 */
class EarlyMoveTests {
    /** A move wanted before confirmation asks for no socket until the handshake is confirmed, then for one, once. */
    @Test
    fun aMoveWantedBeforeConfirmationIsAskedOnceWhenTheHandshakeIsConfirmed() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        assertEquals(emptyList(), f.opened(), "a socket was asked before the handshake was confirmed")
        f.confirm()
        assertEquals(listOf(ELSEWHERE), f.opened(), "the held move was not asked once on confirmation")
    }

    /** Two wants before confirmation: the later one is asked on confirmation, and the earlier never. */
    @Test
    fun theLatestWantBeforeConfirmationIsTheOneAsked() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        f.want(MoveWanted(LATER, RttPrior.CONFIGURED))
        assertEquals(emptyList(), f.opened(), "a socket was asked before the handshake was confirmed")
        f.confirm()
        assertEquals(listOf(LATER), f.opened(), "the latest want was not the one asked")
    }

    /** The route moves away and back to the socket's own address before confirmation: nothing is asked. */
    @Test
    fun aRouteBackToTheSocketsAddressBeforeConfirmationDropsTheHeldMove() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        f.want(MoveWanted(f.home(), RttPrior.CONFIGURED))
        f.confirm()
        assertEquals(emptyList(), f.opened(), "a move the route had come back from was asked")
    }

    /** The route is back where the socket is before confirmation: the move held is given up, whoever said so. */
    @Test
    fun aHeldMoveIsGivenUpOnceTheRouteIsBackOnTheSocket() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        f.stays()
        f.confirm()
        assertEquals(emptyList(), f.opened(), "a move the route had come back from was asked")
    }

    /** A socket on another network under the address the client has is wanted before confirmation: it is asked once confirmed. */
    @Test
    fun aReopenWantedBeforeConfirmationIsAskedOnceWhenTheHandshakeIsConfirmed() {
        val f = Fixture()
        f.reopen()
        assertEquals(emptyList(), f.opened(), "a socket was asked before the handshake was confirmed")
        f.confirm()
        assertEquals(listOf(f.home()), f.opened(), "the network under the same address was not moved to")
    }

    /** The same with no spare id in hand once confirmed: it is asked when the peer sent one. */
    @Test
    fun aReopenWaitsForASpareId() {
        val f = Fixture()
        f.api.availableDcids = 0L
        f.reopen()
        f.confirm()
        assertEquals(emptyList(), f.opened(), "a socket was asked with no id for its path")
        f.api.availableDcids = 1L
        f.confirm()
        assertEquals(listOf(f.home()), f.opened(), "the network under the same address was not moved to")
    }

    /** A connection closed before confirmation asks for no socket once its handshake is confirmed. */
    @Test
    fun aCloseBeforeConfirmationAsksNothingAfterIt() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        f.rig.conn.submit(CloseWork())
        f.rig.pass()
        f.confirm()
        assertEquals(emptyList(), f.opened(), "a socket was asked past the close point")
    }

    /**
     * The way into a VPN before confirmation takes the place of a want held for a network beside it: once the handshake is confirmed, the one
     * socket asked for is the VPN's.
     */
    @Test
    fun theWayIntoAVpnTakesThePlaceOfAWantHeldForANetworkBesideIt() {
        for (need in listOf(Need.Optional, Need.Better)) {
            val f = Fixture()
            f.want(MoveWanted(OTHER_NETWORKS, RttPrior.CONFIGURED))
            f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED, need = need))
            f.confirm()
            assertEquals(listOf(ELSEWHERE), f.opened(), "$need")
        }
    }

    /** An optional want (a way back off a standby link) before confirmation is skipped, never held. */
    @Test
    fun anOptionalWantBeforeConfirmationIsSkippedNotHeld() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED, need = Need.Prompt))
        f.confirm()
        assertEquals(emptyList(), f.opened(), "an optional want waited for confirmation")
    }

    /**
     * A peer that forbade migration is answered as at any time: the socket is asked at once, the connection refuses to
     * follow it, and nothing is asked again on confirmation.
     */
    @Test
    fun aMoveThePeerForbidsIsAskedAtOnceAndNotAgainOnConfirmation() {
        val f = Fixture()
        f.api.peerDisablesActiveMigration = true
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED))
        assertEquals(listOf(ELSEWHERE), f.opened(), "a move the peer forbade was held, not asked and refused")
        f.confirm()
        assertEquals(listOf(ELSEWHERE), f.opened(), "a move the peer forbade was asked again on confirmation")
    }

    /** A client established with its confirmation withheld and spare ids in hand, and a recorder of its socket asks. */
    private class Fixture {
        val api =
            StubQuicheApi().apply {
                withholdConfirmation = true
                availableDcids = SPARE_IDS
            }
        private val asks = ArrayList<SocketAsk>()
        val rig = ConnRig(api, ask = { asks += it })
        private var at = 0L

        init {
            rig.pass(at)
        }

        fun want(wanted: MoveWanted) {
            rig.conn.submit(moveWantedWork(wanted))
            rig.pass(++at)
        }

        /** The route leaves from where the rig's socket is. */
        fun stays() {
            rig.conn.submit(staysWork(SocketTicket.FIRST, MoveWanted(home(), RttPrior.CONFIGURED, network = WIFI, named = WIFI)))
            rig.pass(++at)
        }

        /** The socket's own address is on another network now, and a socket is wanted there. */
        fun reopen() {
            rig.conn.submit(reopenWork(MoveWanted(home(), RttPrior.CONFIGURED, CELL, CELL, need = Need.Optional, asked = WantCause.Reopen)))
            rig.pass(++at)
        }

        /** The handshake is confirmed, and the connection served a few times after it. */
        fun confirm() {
            api.withholdConfirmation = false
            repeat(SERVES) {
                rig.conn.submit(Nudge())
                rig.pass(++at)
            }
        }

        /** The address the rig's socket is bound to, as quiche decodes its sockaddr: the route back home. */
        fun home(): PeerKey = api.decodePeerKey(0L)

        /** Where each second socket asked of the loop leaves from, in order. */
        fun opened(): List<PeerKey> = asks.filterIsInstance<SocketAsk.OpenBeside>().map { it.wanted.bind }
    }

    /** Work that does nothing: it only has the connection served. */
    private class Nudge : ConnWork() {
        override fun run(inside: Inside) = Unit

        override fun gone(end: ConnEnd) = Unit
    }

    /** The application closes the connection. */
    private class CloseWork : ConnWork() {
        override fun run(inside: Inside) = inside.close(QuicError.NoError)

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val SPARE_IDS = 4L
        const val SERVES = 3
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val CELL = NetworkId.Link(NetworkKind.Cellular, 2L)
        val ELSEWHERE = PeerKey.v4(0, 0x7F000002L)
        val OTHER_NETWORKS = PeerKey.v4(0, 0x7F000003L)
        val LATER = PeerKey.v4(0, 0x7F000003L)
    }
}
