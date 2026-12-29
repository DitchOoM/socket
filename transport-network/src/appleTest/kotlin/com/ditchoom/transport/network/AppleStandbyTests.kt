package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.StandbyLink
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkPin
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_status_unsatisfied
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a claim on an Apple device's radio makes of what the system says of a path over it. */
class AppleStandbyTests {
    @Test
    fun aPathThatIsThereOrWouldComeUpAttachesAndNoOtherDoes() {
        for (status in listOf(nw_path_status_satisfied, nw_path_status_satisfiable)) {
            val now = StandbyNow.Unattached.then(NetworkKind.Cellular, status, 5u, LowDataMode.Off)
            val attached = assertIs<StandbyNow.Attached>(now)
            assertEquals<NetworkId>(NetworkId.Link(NetworkKind.Cellular, 5L), attached.network)
            assertSame(StandbyNow.Unattached, attached.then(NetworkKind.Cellular, nw_path_status_unsatisfied, 0u, LowDataMode.Off))
        }
    }

    /** A path without an interface yet is named by its radio, and stays so: a new name would give up the move toward it. */
    @Test
    fun aNetworkKeepsTheNameItAttachedUnder() {
        for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
            val first = assertIs<StandbyNow.Attached>(StandbyNow.Unattached.then(radio, nw_path_status_satisfiable, 0u, LowDataMode.Off))
            assertEquals<NetworkId>(NetworkId.KindOnly(radio), first.network)
            val kind = if (radio == NetworkKind.Wifi) InterfaceKind.Wifi else InterfaceKind.Cellular
            assertEquals<NetworkPin>(NetworkPin.Kind(kind), first.pin)
            val later = assertIs<StandbyNow.Attached>(first.then(radio, nw_path_status_satisfied, 5u, LowDataMode.Off))
            assertEquals(first.network, later.network)
            assertEquals(first.pin, later.pin)
        }
    }

    @Test
    fun lowDataModeForbidsAndRoamingIsUnsaidForCellularAlone() {
        fun terms(
            radio: NetworkKind.Radio,
            lowData: LowDataMode,
        ): RadioTerms = assertIs<StandbyNow.Attached>(StandbyNow.Unattached.then(radio, nw_path_status_satisfied, 5u, lowData)).terms

        for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
            assertSame(NetworkUse.Forbidden, assertIs<RadioTerms.Said>(terms(radio, LowDataMode.On)).use)
        }
        assertSame(NetworkUse.Home, assertIs<RadioTerms.Said>(terms(NetworkKind.Wifi, LowDataMode.Off)).use)
        val cellular = terms(NetworkKind.Cellular, LowDataMode.Off)
        assertEquals(MayMove.Yes, StandbyLink.OnDemand.takes(cellular))
        assertEquals(MayMove.No, StandbyLink.OnDemandNotRoaming.takes(cellular))
        assertEquals(MayMove.No, StandbyLink.OnDemandNotRoaming.takes(AppleStandby.useAhead(NetworkKind.Cellular)))
    }

    /** A claim is a path monitor of the system's: made, asked and let go without a wait. */
    @Test
    fun aClaimIsMadeAndLetGo() {
        val hold = AppleStandby.claim(assertIs<BesideDefault.May>(AroundVpn.Never.beside(DefaultRoute.Link)), NetworkKind.Cellular)
        assertSame(StandbyNow.Unattached, hold.now())
        hold.release()
    }
}
