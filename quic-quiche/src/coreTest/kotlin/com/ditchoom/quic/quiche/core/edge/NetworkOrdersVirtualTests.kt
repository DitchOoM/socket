package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.transport.network.IntoVpn
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whatever the order of a device's network readings and the steps of a connect, the connection ends on the network named last, with at most one
 * second socket and one move for each change of the device's network or address, and none without one. Every order of readings is walked.
 * A VPN is followed as any network is, for the app said so ([IntoVpn.OnceItAnswers]): what else moves a connection into one, [StandbyVpnTests] has.
 */
class NetworkOrdersVirtualTests {
    @Test
    fun everyOrderOfTwoReadingsEndsOnTheNetworkNamedLast() {
        val rig = NetworkOrdersRig()
        val report = walkOrders(0..2, rig::connect)
        assertEquals(emptyList(), report.faults)
    }

    /** The same with the links and the name said apart, both links up with one address, and a VPN that leaves the peer out. */
    @Test
    fun everyOrderOfTwoReadingsSaidApartOrOverASplitTunnelEndsOnTheNetworkNamedLast() {
        val rig = NetworkOrdersRig()
        val report = walkOrders(0..2, rig::connect, says = Says.entries)
        assertEquals(emptyList(), report.faults)
    }

    /** The same for a peer that is this host: whatever the platform says, no question, no socket, no move. */
    @Test
    fun aConnectionToThisHostDoesNothingForAnythingThePlatformSays() {
        val report = walkOrders(0..2, NetworkOrdersRig()::connect, { it.faultOnThisHost() }, Says.entries, PeerReach.ThisHost)
        assertEquals(emptyList(), report.faults)
    }

    @Test
    fun overARealPairEachReadingIsFollowedWithinItsMoves() = onAPair(PairConnect.Plain) { it.fault() }

    @Test
    fun aReadingWhileEarlyDataIsOnItsWayIsFollowedAndTheDataKept() = onAPair(PairConnect.EarlyData) { it.fault() }

    @Test
    fun aPeerThatForbidsMovesIsNeverMovedOn() =
        onAPair(PairConnect.PeerForbidsMoves) { walked ->
            val then = walked.came.then
            when {
                walked.came.moves > 0 -> "moved"
                then is Came.Then.Asked && !then.answered -> "a request was not answered"
                else -> null
            }
        }

    @Test
    fun aStandbyLinkHeldChangesNothingWhileTheDefaultRouteAnswers() = onAPair(PairConnect.StandbyHeld) { it.fault() }

    private fun onAPair(
        kind: PairConnect,
        fault: (Walked) -> String?,
    ) {
        val pair = NetworkOrdersPair(kind)
        val report = walkOrders(0..1, pair::connect, fault)
        assertEquals(emptyList(), report.faults)
    }
}
