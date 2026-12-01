package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.decodePathKey
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.path.MoveWanted
import com.ditchoom.socket.quic.core.path.Need
import com.ditchoom.socket.quic.core.path.SocketAsk
import com.ditchoom.socket.quic.core.testing.ConnRig
import com.ditchoom.socket.quic.core.time.RttPrior
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A client's socket wanted elsewhere before its handshake is confirmed (RFC 9000 §9) is held, and asked once, when the
 * handshake is confirmed: the latest want in place of earlier ones, none once the route came back to the socket's own
 * address or the connection is closing, and an optional want never. A peer that forbade migration is answered as at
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

    /** An optional want (a way back off a standby link) before confirmation is skipped, never held. */
    @Test
    fun anOptionalWantBeforeConfirmationIsSkippedNotHeld() {
        val f = Fixture()
        f.want(MoveWanted(ELSEWHERE, RttPrior.CONFIGURED, need = Need.Optional))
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
            rig.conn.submit(MoveWantedWork(wanted))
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
        fun home(): PathKey = api.decodePathKey(0L)

        /** Where each second socket asked of the loop leaves from, in order. */
        fun opened(): List<PathKey> = asks.filterIsInstance<SocketAsk.OpenBeside>().map { it.wanted.bind }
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
        val ELSEWHERE = PathKey(4, 0, 0L, 0x7F000002L)
        val LATER = PathKey(4, 0, 0L, 0x7F000003L)
    }
}
