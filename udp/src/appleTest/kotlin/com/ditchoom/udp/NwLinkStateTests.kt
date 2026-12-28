package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A ready connection whose path names no address yet is not open: no link states a wildcard with port 0 as where it leaves from. */
class NwLinkStateTests {
    private val ended = NwLinkState.Ended(DatagramRefusal.LinkRefusal.Closed)

    @Test
    fun aReadyConnectionWithoutAnAddressIsNotReady() {
        assertSame(NwLinkState.Unlocated, readyWhen(PeerKey.Unknown))
        assertSame(NwLinkState.Unlocated, readyWhen(PeerKey.v4(0, 0L)))
        assertSame(NwLinkState.Unlocated, readyWhen(PeerKey.v6(0, 0L, 0L)))
        assertSame(NwLinkState.Ready, readyWhen(PeerKey.v4(4242, 0x7f000001L)))
        assertSame(NwLinkState.Ready, readyWhen(PeerKey.v6(4242, 0L, 1L)))
    }

    @Test
    fun anUnlocatedConnectionIsOpenFromTheUpdateThatNamesAnAddress() {
        assertSame(NwLinkState.Unlocated, NwLinkState.Starting.movedBy(NwLinkState.Unlocated).moved())
        assertSame(NwMove.Stays, NwLinkState.Unlocated.movedBy(NwLinkState.Unlocated))
        assertSame(NwMove.Stays, NwLinkState.Unlocated.movedBy(NwLinkState.Starting))
        assertSame(NwLinkState.Ready, NwLinkState.Unlocated.movedBy(NwLinkState.Ready).moved())
        assertSame(ended, NwLinkState.Unlocated.movedBy(ended).moved())
    }

    @Test
    fun aReadyConnectionOnlyEnds() {
        assertSame(NwMove.Stays, NwLinkState.Ready.movedBy(NwLinkState.Unlocated))
        assertSame(NwMove.Stays, NwLinkState.Ready.movedBy(NwLinkState.Ready))
        assertSame(ended, NwLinkState.Ready.movedBy(ended).moved())
        assertSame(NwMove.Stays, ended.movedBy(NwLinkState.Ready))
        assertSame(NwLinkState.Ready, NwLinkState.Starting.movedBy(NwLinkState.Ready).moved())
        assertIs<NwLinkState.Ended>(NwLinkState.Starting.movedBy(ended).moved())
    }

    // The two callbacks (state handler, path handler) run on one concurrent queue: these apply the pure steps of NwDatagramLink in the
    // order a test forces, the way the link's compare-and-set does.
    private class Model {
        var state: NwLinkState = NwLinkState.Starting

        /** The state handler said ready and read [local] from the path. */
        fun stateHandlerSaysReady(local: PeerKey) = move(readyWhen(local))

        /** A path update, or any other ask ([NwDatagramLink.locate]), read [local]. */
        fun asked(local: PeerKey) {
            val move = state.locatedBy(local)
            if (move is NwMove.To) state = move.state
        }

        /** The open's bound is up. */
        fun boundUp() = move(state.endedAtBound())

        private fun move(next: NwLinkState) {
            val move = state.movedBy(next)
            if (move is NwMove.To) state = move.state
        }
    }

    private val none = PeerKey.Unknown
    private val named = PeerKey.v4(4242, 0x7f000001L)

    @Test
    fun theAddressComesBeforeReadyAndTheReadStateHandlerMissedIt() {
        // The lost update: the path handler read the address while the link was Starting (it only acts on Unlocated), the state handler had
        // read none before it, and moved the link to Unlocated after. The ask that follows every move into Unlocated finds the address.
        val link = Model()
        link.asked(named)
        assertSame(NwLinkState.Starting, link.state)
        link.stateHandlerSaysReady(none)
        assertSame(NwLinkState.Unlocated, link.state)
        link.asked(named)
        assertSame(NwLinkState.Ready, link.state)
    }

    @Test
    fun theAddressComesBeforeReadyAndTheStateHandlerReadsIt() {
        val link = Model()
        link.stateHandlerSaysReady(named)
        assertSame(NwLinkState.Ready, link.state)
    }

    @Test
    fun theAddressComesAfterReady() {
        val link = Model()
        link.stateHandlerSaysReady(none)
        link.asked(none)
        assertSame(NwLinkState.Unlocated, link.state)
        link.asked(named)
        assertSame(NwLinkState.Ready, link.state)
        // Ready only ends: another ask changes nothing.
        link.asked(none)
        assertSame(NwLinkState.Ready, link.state)
    }

    @Test
    fun theAddressNeverComesAndTheBoundSaysWhatHappened() {
        val link = Model()
        link.stateHandlerSaysReady(none)
        link.asked(none)
        link.asked(PeerKey.v4(0, 0L))
        link.boundUp()
        val ended = assertIs<NwLinkState.Ended>(link.state)
        assertEquals(readyWithoutAddress(), ended.refusal)
        assertTrue(ended.refusal != DatagramRefusal.LinkRefusal.NetworkGone)
        // Later asks do not bring it back.
        link.asked(named)
        assertIs<NwLinkState.Ended>(link.state)
    }

    @Test
    fun theBoundOfAConnectionThatNeverWasReadyIsNetworkGone() {
        val link = Model()
        link.boundUp()
        assertEquals(DatagramRefusal.LinkRefusal.NetworkGone, assertIs<NwLinkState.Ended>(link.state).refusal)
    }

    @Test
    fun onlyAnUnlocatedLinkWaitsForAnAddress() {
        assertSame(NwMove.Stays, NwLinkState.Starting.locatedBy(named))
        assertSame(NwMove.Stays, NwLinkState.Ready.locatedBy(named))
        assertSame(NwMove.Stays, ended.locatedBy(named))
        assertSame(NwMove.Stays, NwLinkState.Unlocated.locatedBy(none))
        assertSame(NwLinkState.Ready, NwLinkState.Unlocated.locatedBy(named).moved())
    }

    private fun NwMove.moved(): NwLinkState = (this as NwMove.To).state
}
