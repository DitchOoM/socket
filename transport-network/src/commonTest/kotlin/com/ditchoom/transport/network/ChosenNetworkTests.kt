@file:OptIn(InternalSocketApi::class, InternalAddressApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.network.InterfaceState
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkInterfaceInfo
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkEnd
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.VpnSeen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The network a connection that cannot move is put on, and when it is over for it: no socket, a device the test sets. */
class ChosenNetworkTests {
    private class Device(
        first: NetworkId,
    ) : NetworkMonitor {
        override val state = MutableStateFlow(up(first))
        override val linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.NotReported)
        override val observationCount = MutableStateFlow(0L)

        override fun close() = Unit
    }

    /** Mobile, which attaches when the test says. */
    private class Mobile :
        StandbySource.Claimable,
        StandbyHold<NetworkKind.Cellular> {
        val attached = MutableStateFlow<StandbyNow>(StandbyNow.Unattached)
        var claims = 0
        var released = 0

        override val pace = StandbyPace()

        override fun useAhead(radio: NetworkKind.Radio): RadioTerms = RadioTerms.Said(NetworkUse.Home)

        @Suppress("UNCHECKED_CAST")
        override fun <R : NetworkKind.Radio> claim(
            beside: BesideDefault.May,
            radio: R,
        ): StandbyHold<R> = (this as StandbyHold<R>).also { claims++ }

        override fun now(): StandbyNow = attached.value

        override val changes: Flow<StandbyNow> get() = attached

        override fun release() {
            released++
        }
    }

    private val wifi = NetworkId.Link(NetworkKind.Wifi, 1L)
    private val cable = NetworkId.Link(NetworkKind.Ethernet, 3L)
    private val vpn = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 9L)
    private val far = Dialed.Target(Dial("192.0.2.1", 443))
    private val attached = StandbyNow.Attached(MOBILE, NetworkPin.Handle(MOBILE.handle), RadioTerms.Said(NetworkUse.Home))

    /** The cards of a host, as it lists them at each asking. */
    private var cards =
        listOf(
            card("eth0", 2, NetworkKind.Ethernet),
            card("eth1", 3, NetworkKind.Ethernet),
            card("lo", 4, NetworkKind.Ethernet, InterfaceState.Up.Loopback),
        )

    /** The names of those that lead to the host alone. */
    private var switches = emptySet<String>()

    private fun card(
        name: String,
        index: Long,
        kind: NetworkKind,
        state: InterfaceState = InterfaceState.Up.Linked,
    ) = NetworkInterfaceInfo(name, InterfaceIndex(index), kind, listOf(IpAddress("192.0.2.$index")), state)

    private suspend fun taken(
        device: Device,
        allowed: AllowedNetworks,
        platform: BindingPlatform,
        source: StandbySource = StandbySource.None,
        around: AroundVpn = AroundVpn.Never,
    ): NetworkTaken =
        AllowedRoutes(allowed, around, far, device, platform, { switches }) { cards }.taken(source) { NetworkLookup.OffChoice }

    private fun NetworkTaken.held(): NetworkHold = assertIs<NetworkTaken.On>(this).hold

    private fun NetworkHold.pin(): NetworkPin = assertIs<NetworkBinding.To>(route.binding).pin

    private fun NetworkTaken.whyNot(): NetworkRefusal = assertIs<NetworkTaken.Refused>(this).why

    @Test
    fun aHostPutsItOnTheCardThatIsNamedThoughAnotherIsTheDefaultOne() =
        runTest {
            val device = Device(NetworkId.Link(NetworkKind.Ethernet, 2L))
            val named = AllowedNetworks.only(InterfaceName("eth1"))
            assertEquals<NetworkPin>(NetworkPin.Interface(3), taken(device, named, BindingPlatform.Posix).held().pin())
            assertEquals<NetworkPin>(
                NetworkPin.Interface(2),
                taken(device, AllowedNetworks.only(InterfaceName("eth0")), BindingPlatform.Posix).held().pin(),
            )
            assertEquals(
                NetworkRefusal.NoneIsHere,
                taken(device, AllowedNetworks.only(InterfaceName("eth7")), BindingPlatform.Posix).whyNot(),
            )
            assertEquals(
                NetworkRefusal.NoneIsHere,
                taken(device, AllowedNetworks.only(InterfaceName("lo")), BindingPlatform.Posix).whyNot(),
            )
        }

    /** A bridge of containers is of the Ethernet type and listed first: a dial on it reaches nothing. */
    @Test
    fun aChoiceByKindBesideTheDefaultIsACardThatLeadsOffTheHost() =
        runTest {
            cards =
                listOf(
                    card("docker0", 7, NetworkKind.Ethernet),
                    card("eth0", 3, NetworkKind.Ethernet),
                    card("wlan0", 2, NetworkKind.Wifi),
                )
            switches = setOf("docker0")
            val onWifi = Device(NetworkId.Link(NetworkKind.Wifi, 2L))
            val wired = AllowedNetworks.only(InterfaceKind.Wired)
            assertEquals<NetworkPin>(NetworkPin.Interface(3), taken(onWifi, wired, BindingPlatform.Posix).held().pin())
            val named = AllowedNetworks.only(InterfaceName("docker0"))
            assertEquals<NetworkPin>(
                NetworkPin.Interface(7),
                taken(onWifi, named, BindingPlatform.Posix).held().pin(),
                "asked for by its name",
            )
            val inside = Device(NetworkId.Link(NetworkKind.Ethernet, 7L))
            assertEquals<NetworkPin>(
                NetworkPin.Interface(7),
                taken(inside, wired, BindingPlatform.Posix).held().pin(),
                "a container's own default",
            )
            cards = cards.filter { it.name != "eth0" }
            assertIs<NetworkTaken.Refused>(taken(onWifi, wired, BindingPlatform.Posix))
        }

    @Test
    fun aHostGoesAroundItsVpnOnlyWithTheAppsWord() =
        runTest {
            val device = Device(vpn)
            val named = AllowedNetworks.only(InterfaceName("eth1"))
            assertEquals(NetworkRefusal.BesideVpn, taken(device, named, BindingPlatform.Posix).whyNot())
            assertEquals<NetworkPin>(
                NetworkPin.Interface(3),
                taken(device, named, BindingPlatform.Posix, around = AroundVpn.Allowed).held().pin(),
            )
        }

    @Test
    fun aPlatformThatPutsNoSocketAnywhereRefuses() =
        runTest {
            assertEquals(
                NetworkRefusal.CannotChoose,
                taken(Device(wifi), AllowedNetworks.only(InterfaceKind.Wifi), BindingPlatform.None).whyNot(),
            )
        }

    @Test
    fun mobileIsAskedForWhenOnlyMobileMayBeUsedAndGivenBackOnce() =
        runTest(UnconfinedTestDispatcher()) {
            val radio = Mobile()
            val asking = async { taken(Device(wifi), AllowedNetworks.only(InterfaceKind.Cellular), BindingPlatform.Android, radio) }
            assertTrue(asking.isActive, "taken before it was there")
            radio.attached.value = attached
            val hold = asking.await().held()
            assertEquals<NetworkPin>(NetworkPin.Handle(MOBILE.handle), hold.pin())
            assertEquals(listOf(1, 0), listOf(radio.claims, radio.released))
            hold.release()
            assertEquals(1, radio.released)
        }

    @Test
    fun aDialGivenUpWhileMobileComesGivesTheRadioBack() =
        runTest(UnconfinedTestDispatcher()) {
            val radio = Mobile()
            val asking = async { taken(Device(wifi), AllowedNetworks.only(InterfaceKind.Cellular), BindingPlatform.Android, radio) }
            asking.cancel()
            assertEquals(listOf(1, 1), listOf(radio.claims, radio.released))
        }

    @Test
    fun aVpnThatComesUpWhileMobileIsAskedForRefusesTheDial() =
        runTest(UnconfinedTestDispatcher()) {
            val radio = Mobile()
            val device = Device(wifi)
            val asking = async { taken(device, AllowedNetworks.only(InterfaceKind.Cellular), BindingPlatform.Android, radio) }
            device.state.value = up(vpn)
            radio.attached.value = attached
            assertEquals(NetworkRefusal.BesideVpn, asking.await().whyNot())
            assertEquals(1, radio.released)
        }

    @Test
    fun besideAVpnMobileIsNotAskedFor() =
        runTest {
            val radio = Mobile()
            assertEquals(
                NetworkRefusal.BesideVpn,
                taken(Device(vpn), AllowedNetworks.only(InterfaceKind.Cellular), BindingPlatform.Android, radio).whyNot(),
            )
            assertEquals(0, radio.claims)
        }

    @Test
    fun theNetworkIsOverWhenTheSystemTakesItAway() =
        runTest(UnconfinedTestDispatcher()) {
            val radio = Mobile().apply { attached.value = this@ChosenNetworkTests.attached }
            val hold = taken(Device(wifi), AllowedNetworks.only(InterfaceKind.Cellular), BindingPlatform.Android, radio).held()
            val over = async { hold.changed(NetworkStands.Yet) }
            assertSame(NetworkStands.Yet, hold.now())
            radio.attached.value = StandbyNow.Unattached
            assertEquals<NetworkStands>(NetworkStands.Ended(NetworkEnd.Gone), over.await())
        }

    @Test
    fun aHostsCardIsOverWhenTheHostListsItNoMore() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(NetworkId.Link(NetworkKind.Ethernet, 2L))
            val hold = taken(device, AllowedNetworks.only(InterfaceName("eth1")), BindingPlatform.Posix).held()
            val over = async { hold.changed(NetworkStands.Yet) }
            device.linkAddresses.value = LinkAddresses.Reported(emptyMap())
            assertTrue(over.isActive, "news of another card ends nothing")
            cards = cards.filter { it.name != "eth1" }
            device.state.value = up(cable)
            assertEquals<NetworkStands>(NetworkStands.Ended(NetworkEnd.Gone), over.await())
        }

    /** A device that says nothing for a moment is no loss, and a VPN that comes up is none either: the hold stands. */
    @Test
    fun aVpnThatComesUpEndsNothingAndOnlyTheNetworkGoingDoes() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(wifi)
            val hold = taken(device, AllowedNetworks.only(InterfaceKind.Wifi), BindingPlatform.Android).held()
            val over = async { hold.changed(NetworkStands.Yet) }
            device.state.value = NetworkState.Unknown
            device.state.value = NetworkState.Offline
            device.state.value = up(MOBILE)
            assertTrue(over.isActive)
            device.state.value = up(vpn)
            val beside = over.await()
            assertEquals<NetworkStands>(
                NetworkStands.BesideVpn(VpnSeen.IsOne, vpn.handle),
                beside,
                "a VPN that comes up ends no connection that runs",
            )
            device.state.value = up(MOBILE)
            assertEquals(NetworkStands.Yet, hold.changed(beside), "and the VPN going again puts it back")
        }

    @Test
    fun withTheAppsWordAVpnEndsNothing() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(wifi)
            val hold = taken(device, AllowedNetworks.only(InterfaceKind.Wifi), BindingPlatform.Android, around = AroundVpn.Allowed).held()
            val over = async { hold.changed(NetworkStands.Yet) }
            device.state.value = up(vpn)
            assertTrue(over.isActive)
            over.cancel()
        }

    private companion object {
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2L)

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}
