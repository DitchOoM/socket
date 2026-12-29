package com.ditchoom.transport.network

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.IpAddress
import com.ditchoom.network.AddressOwner
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.VpnSeen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a choice of networks leaves of the device, as every connection that moves sees it. */
class AllowedRoutesTests {
    private class Device(
        first: NetworkId,
    ) : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(up(first))
        override val linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.NotReported)
        override val observationCount = MutableStateFlow(0L)

        override fun close() = Unit
    }

    private val wifi = NetworkId.Link(NetworkKind.Wifi, 1L)
    private val mobile = NetworkId.Link(NetworkKind.Cellular, 2L)
    private val cable = NetworkId.Link(NetworkKind.Ethernet, 3L)

    private fun vpnOver(vararg below: NetworkKind) = NetworkId.Link(NetworkKind.Vpn(below.toSet()), VPN_HANDLE)

    private val both = setOf(NetworkKind.Wifi, NetworkKind.Cellular)
    private val onlyWifi = AllowedNetworks.only(InterfaceKind.Wifi)
    private val onlyMobile = AllowedNetworks.only(InterfaceKind.Cellular)
    private val far = Dialed.Target(Dial("192.0.2.1", 443))

    private fun on(
        device: NetworkMonitor,
        allowed: AllowedNetworks,
        platform: BindingPlatform = BindingPlatform.Android,
        around: AroundVpn = AroundVpn.Never,
    ) = AllowedRoutes(allowed, around, far, device, platform)

    private fun AllowedRoutes.whyNot(radios: Set<NetworkKind.Radio>): NetworkRefusal = assertIs<FirstRoute.None>(first(radios)).failure.why

    @Test
    fun withEveryNetworkAllowedTheDeviceIsItself() {
        val device = Device(mobile)
        val routes = on(device, AllowedNetworks.All)
        assertSame<NetworkMonitor>(device, routes.monitor)
        assertSame<StandbySource>(StandbySource.None, routes.standby(StandbySource.None))
        assertSame<DialRoute>(DialRoute.OfTheSystem, assertIs<RouteAnswer.By>(routes.system()).route)
        assertSame(FirstRoute.System, routes.first(both))
    }

    /** What the owner is asked: a VPN is the networks below it, and one whose networks below are not told is not known to be allowed. */
    @Test
    fun aVpnCountsAsWhatCarriesIt() {
        val kinds = { below: Array<NetworkKind> -> on(Device(vpnOver(*below)), onlyWifi).system() }
        assertIs<RouteAnswer.By>(kinds(arrayOf(NetworkKind.Wifi)))
        assertEquals(NetworkRefusal.NoneIsHere, assertIs<RouteAnswer.Refused>(kinds(arrayOf(NetworkKind.Cellular))).failure.why)
        assertEquals(NetworkRefusal.KindUntold, assertIs<RouteAnswer.Refused>(kinds(emptyArray())).failure.why)
    }

    /** An iPhone's VPN is a link of no named kind: over mobile or not, it does not say, so it is never taken for "not mobile". */
    @Test
    fun aLinkOfNoNamedKindMayBeAVpnOverMobile() {
        val unnamed = NetworkId.Link(NetworkKind.Other("utun4"), 9L)
        val routes = on(Device(unnamed), AllowedNetworks.allBut(InterfaceKind.Cellular))
        assertEquals(NetworkRefusal.KindUntold, assertIs<RouteAnswer.Refused>(routes.system()).failure.why)
        assertEquals(NetworkRefusal.KindUntold, routes.whyNot(both))
    }

    @Test
    fun aDefaultNetworkThatIsNotAllowedIsNoNetworkAndTheWatchSaysSoOnce() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(wifi)
            val seen = on(device, onlyWifi).monitor
            val told = ArrayList<NetworkState>()
            val watch = launch { seen.state.toList(told) }
            device.state.value = up(mobile)
            device.state.value = up(cable)
            device.state.value = up(wifi)
            watch.cancel()
            assertEquals(listOf(up(wifi), NetworkState.Offline, up(wifi)), told)
            device.state.value = up(vpnOver(NetworkKind.Cellular))
            assertEquals<NetworkState>(NetworkState.Unknown, seen.state.value, "a VPN that is not allowed is still in the way")
        }

    @Test
    fun theLinksOfANetworkThatIsNotAllowedAreNotThere() {
        val device = Device(wifi)
        device.linkAddresses.value = LinkAddresses.Reported(mapOf(wifi to emptySet(), mobile to emptySet()))
        val seen = on(device, onlyWifi).monitor.linkAddresses.value
        assertEquals(setOf<NetworkId>(wifi), assertIs<LinkAddresses.Reported>(seen).byLink.keys)
    }

    @Test
    fun aRadioThatIsNotAllowedIsNeverAskedFor() {
        val radios = FakeRadios()
        val beside = assertIs<BesideDefault.May>(AroundVpn.Never.beside(defaultRouteOf(up(wifi))))
        val narrowed = assertIs<StandbySource.Holdable>(on(Device(wifi), onlyWifi).standby(radios))
        assertEquals<RadioTerms>(RadioTerms.Said(NetworkUse.Forbidden), narrowed.useAhead(NetworkKind.Cellular))
        narrowed.claim(beside, NetworkKind.Cellular).release()
        narrowed.keep(beside).release()
        assertEquals(emptyList(), radios.claimed)
        narrowed.claim(beside, NetworkKind.Wifi)
        assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Wifi), radios.claimed)
    }

    @Test
    fun theFirstSocketGoesWhereItMay() {
        assertSame(FirstRoute.System, on(Device(wifi), onlyWifi).first(both))
        assertEquals<FirstRoute>(FirstRoute.Of(NetworkKind.Cellular), on(Device(wifi), onlyMobile).first(both))
        assertEquals<FirstRoute>(
            FirstRoute.Of(NetworkKind.Cellular),
            on(Device(mobile), onlyMobile).first(both),
            "held, as Wi-Fi would end it",
        )
        assertSame(FirstRoute.System, on(Device(mobile), AllowedNetworks.allBut(InterfaceKind.Wired)).first(both))
        assertEquals(NetworkRefusal.CannotChoose, on(Device(wifi), onlyMobile).whyNot(emptySet()))
        assertEquals(NetworkRefusal.NoneIsHere, on(Device(wifi), AllowedNetworks.only(InterfaceKind.Wired)).whyNot(both))
        assertEquals(NetworkRefusal.NameUntold, on(Device(wifi), AllowedNetworks.only(InterfaceName("en0"))).whyNot(both))
    }

    /** Node binds no socket to a network: the allowed one may be the default, and the dial is refused all the same. */
    @Test
    fun whereNoSocketIsBoundToANetworkEvenTheAllowedOneIsRefused() {
        val routes = on(Device(wifi), onlyWifi, BindingPlatform.None)
        assertEquals(NetworkRefusal.CannotChoose, routes.whyNot(emptySet()))
        assertEquals(NetworkRefusal.CannotChoose, assertIs<RouteAnswer.Refused>(routes.system()).failure.why)
    }

    @Test
    fun aWifiThatIsNotHereFailsAtOnceAndMobileIsAskedFor() {
        val device = Device(mobile)
        device.linkAddresses.value = LinkAddresses.Reported(mapOf(mobile to emptySet()))
        assertEquals(NetworkRefusal.NoneIsHere, on(device, onlyWifi).whyNot(both))
        device.linkAddresses.value = LinkAddresses.Reported(mapOf(mobile to emptySet(), wifi to emptySet()))
        assertEquals<FirstRoute>(FirstRoute.Of(NetworkKind.Wifi), on(device, onlyWifi).first(both))
        val cabled = Device(cable)
        cabled.linkAddresses.value = LinkAddresses.Reported(mapOf(cable to emptySet()))
        assertEquals<FirstRoute>(FirstRoute.Of(NetworkKind.Cellular), on(cabled, onlyMobile).first(both))
    }

    /** Before the device's first word it is not known what it is on, which is not that nothing is there. */
    @Test
    fun aDeviceThatHasSaidNothingYetIsWaitedForAndNotCalledEmpty() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(wifi)
            device.state.value = NetworkState.Unknown
            val routes = on(device, onlyWifi)
            assertEquals(NetworkRefusal.KindUntold, routes.whyNot(both))
            val waits = launch { routes.heard() }
            assertTrue(waits.isActive)
            device.state.value = up(wifi)
            assertTrue(waits.isCompleted)
            assertSame(FirstRoute.System, routes.first(both))
        }

    @Test
    fun nothingGoesBesideAVpnUnlessTheConnectionMay() {
        val overWifi = Device(vpnOver(NetworkKind.Wifi))
        val overMobile = Device(vpnOver(NetworkKind.Cellular))
        assertEquals(NetworkRefusal.BesideVpn, on(overWifi, onlyMobile).whyNot(both))
        assertEquals(NetworkRefusal.BesideVpn, on(overMobile, onlyWifi).whyNot(both))
        assertEquals<FirstRoute>(FirstRoute.Of(NetworkKind.Cellular), on(overWifi, onlyMobile, around = AroundVpn.Allowed).first(both))
        assertEquals<FirstRoute>(FirstRoute.Of(NetworkKind.Wifi), on(overMobile, onlyWifi, around = AroundVpn.Allowed).first(both))
        // The VPN itself is allowed: nobody goes around it for that, whatever they may.
        for (around in listOf(
            AroundVpn.Never,
            AroundVpn.Allowed,
        )) {
            assertSame(FirstRoute.System, on(overWifi, onlyWifi, around = around).first(both))
        }
    }

    /** With the Wi-Fi below the VPN not here, there is nothing the VPN keeps the connection from. */
    @Test
    fun aNetworkThatIsNotHereIsNotTheVpnsFault() {
        val device = Device(vpnOver(NetworkKind.Cellular))
        device.linkAddresses.value = LinkAddresses.Reported(mapOf(mobile to emptySet()))
        assertEquals(NetworkRefusal.NoneIsHere, on(device, onlyWifi).whyNot(both))
    }

    /** What the radio attached a moment ago is asked again as the socket is opened: a VPN came up in between. */
    @Test
    fun aSocketIsPutOnANetworkByTheWordOfThatMoment() {
        val device = Device(wifi)
        val pin = NetworkPin.Handle(mobile.handle)
        val never = on(device, AllowedNetworks.All)
        val allowed = on(device, AllowedNetworks.All, around = AroundVpn.Allowed)
        assertEquals(pin, assertIs<NetworkBinding.To>(assertIs<BindAnswer.By>(never.on(pin)).binding).pin)
        device.state.value = up(vpnOver(NetworkKind.Wifi))
        assertEquals(NetworkRefusal.BesideVpn, assertIs<BindAnswer.Refused>(never.on(pin)).failure.why)
        assertIs<BindAnswer.By>(allowed.on(pin))
        assertIs<BindAnswer.By>(never.on(NetworkPin.Handle(VPN_HANDLE)), "the VPN's own network goes around nothing")
        device.state.value = NetworkState.Unknown
        assertEquals(NetworkRefusal.BesideVpn, assertIs<BindAnswer.Refused>(never.on(pin)).failure.why, "it may be a VPN")
    }

    /** A VPN comes up while a socket on a radio lives, another takes its place, and that goes: the socket is beside each, and never lost. */
    @Test
    fun aSocketBesideAVpnIsToldSoWhileThereIsOne() =
        runTest(UnconfinedTestDispatcher()) {
            val device = Device(wifi)
            val pin = NetworkPin.Handle(mobile.handle)
            val told = ArrayList<NetworkStands>()
            val atWill = ArrayList<NetworkStands>()
            val watches =
                listOf(
                    launch { on(device, AllowedNetworks.All).standing(pin).toList(told) },
                    launch { on(device, AllowedNetworks.All, around = AroundVpn.Allowed).standing(pin).toList(atWill) },
                )
            val next = NetworkId.Link(NetworkKind.Vpn(), VPN_HANDLE + 1)
            for (state in listOf(
                NetworkState.Unknown,
                up(vpnOver(NetworkKind.Wifi)),
                up(next),
                up(cable),
                NetworkState.Offline,
                up(NetworkId.Unidentified),
            )) {
                device.state.value = state
            }
            watches.forEach { it.cancel() }
            assertEquals(
                listOf(
                    NetworkStands.Yet,
                    NetworkStands.BesideVpn(VpnSeen.IsOne, VPN_HANDLE),
                    NetworkStands.BesideVpn(VpnSeen.IsOne, VPN_HANDLE + 1),
                    NetworkStands.Yet,
                    NetworkStands.BesideVpn(VpnSeen.MayBeOne, 0L),
                ),
                told,
            )
            assertEquals(listOf<NetworkStands>(NetworkStands.Yet), atWill)
        }

    /** What a connection the platform routes is beside: a VPN that takes the route from it, and no network of no name after another of none. */
    @Test
    fun aRoutedConnectionIsBesideAVpnThatTakesItsRoute() {
        val device = Device(wifi)
        val routes = on(device, AllowedNetworks.All)
        assertEquals(NetworkStands.Yet, routes.standsOver(wifi, RouteLeads.Here))
        device.state.value = up(vpnOver(NetworkKind.Wifi))
        assertEquals(NetworkStands.BesideVpn(VpnSeen.IsOne, VPN_HANDLE), routes.standsOver(wifi, RouteLeads.Elsewhere))
        assertEquals(NetworkStands.Yet, routes.standsOver(wifi, RouteLeads.Here), "the VPN carries other addresses only")
        assertEquals(NetworkStands.Yet, routes.standsOver(vpnOver(NetworkKind.Wifi), RouteLeads.Elsewhere), "it is in there")
        assertEquals(
            NetworkStands.BesideVpn(VpnSeen.IsOne, VPN_HANDLE),
            on(device, onlyMobile).standsOver(mobile, RouteLeads.Here),
            "a dial there would be refused",
        )
        device.state.value = up(NetworkId.Unidentified)
        assertEquals(NetworkStands.BesideVpn(VpnSeen.MayBeOne, 0L), routes.standsOver(wifi, RouteLeads.Elsewhere))
        assertEquals(NetworkStands.Yet, routes.standsOver(NetworkId.KindOnly(NetworkKind.Other("en0")), RouteLeads.Elsewhere))
    }

    /** What ICE and an offered path ask: which of this device's addresses to bind, and so to tell a peer. */
    @Test
    fun anAddressBesideAVpnIsNeitherBoundNorTold() {
        val device = Device(wifi)
        val ofWifi = IpAddress("192.0.2.7")
        val ofMobile = IpAddress("192.0.2.8")
        val ofVpn = IpAddress("192.0.2.9")
        val vpn = vpnOver(NetworkKind.Wifi)
        val links = mapOf<NetworkId, Set<IpAddress>>(wifi to setOf(ofWifi), mobile to setOf(ofMobile), vpn to setOf(ofVpn))
        device.linkAddresses.value = LinkAddresses.Reported(links)
        val never = on(device, AllowedNetworks.All)
        val nobodys = IpAddress("192.0.2.99")

        fun AllowedRoutes.told() = listOf(ofWifi, ofMobile, ofVpn, nobodys).filter { at(it) is AddressUse.With }
        assertEquals(listOf(ofWifi, ofMobile, ofVpn, nobodys), never.told(), "without a VPN")
        device.state.value = up(vpn)
        assertEquals(listOf(ofVpn), never.told())
        assertEquals(NetworkRefusal.BesideVpn, assertIs<AddressUse.Not>(never.at(ofWifi)).failure.why)
        assertIs<AddressUse.With>(never.at(IpAddress.LoopbackV4))
        assertEquals(4, on(device, AllowedNetworks.All, around = AroundVpn.Allowed).told().size)
        assertEquals(listOf(ofWifi, ofVpn), on(device, onlyWifi, around = AroundVpn.Allowed).told())
        val bound = assertIs<AddressUse.With>(on(device, AllowedNetworks.All, around = AroundVpn.Allowed).at(ofMobile)).binding
        assertEquals<NetworkPin>(NetworkPin.Handle(mobile.handle), assertIs<NetworkBinding.To>(bound).pin, "Android routes by the network")
        val apple = on(device, AllowedNetworks.All, BindingPlatform.Apple, AroundVpn.Allowed)
        assertSame<NetworkBinding>(NetworkBinding.DefaultRoute, assertIs<AddressUse.With>(apple.at(ofMobile)).binding, "by the address")
    }

    /** A network with IPv6 alone lends its applications an IPv4 address that Android puts in no list (RFC 7335). It is that network's, so a socket on it is pinned there. */
    @Test
    fun aLentAddressIsOfTheNetworkWithoutIpv4() {
        val device = Device(wifi)
        val lent = IpAddress("192.0.0.4")
        val ofWifi = IpAddress("192.0.2.4")

        fun told(vararg links: Pair<NetworkId, Set<IpAddress>>): AddressUse {
            device.linkAddresses.value = LinkAddresses.Reported(mapOf(*links))
            return on(device, AllowedNetworks.All).at(lent)
        }
        val six = setOf(IpAddress("2001:db8:5::1"))
        val pinned = assertIs<AddressUse.With>(told(mobile to six, wifi to setOf(ofWifi))).binding
        assertEquals<NetworkPin>(NetworkPin.Handle(mobile.handle), assertIs<NetworkBinding.To>(pinned).pin)
        for (nobodys in listOf(told(mobile to six, cable to six), told(wifi to setOf(ofWifi)))) {
            assertSame<NetworkBinding>(NetworkBinding.DefaultRoute, assertIs<AddressUse.With>(nobodys).binding)
        }
        assertEquals(AddressOwner.Unclaimed, device.linkAddresses.value.holderOf(IpAddress("192.0.0.8")))
        assertEquals(AddressOwner.NotReported, LinkAddresses.NotReported.holderOf(lent))
    }

    /** The JVM does not say which network has an address, and calls a tunnel a network of no named kind like every other. Where the system sends from can still be asked. */
    @Test
    fun theAddressTheSystemSendsFromIsNotBesideItsDefaultNetwork() {
        val device = Device(wifi)
        val tunnels = IpAddress("10.8.0.2")
        val ofWifi = IpAddress("192.0.2.4")
        val out = SystemSources.Are(setOf(tunnels))
        val never = on(device, AllowedNetworks.All, BindingPlatform.None)

        fun AllowedRoutes.told(sources: SystemSources) = listOf(tunnels, ofWifi).filter { at(it, sources) is AddressUse.With }
        for (default in listOf(NetworkId.Link(NetworkKind.Other("utun3"), 7), vpnOver())) {
            device.state.value = up(default)
            assertEquals(emptyList(), never.told(SystemSources.Untold), "$default")
            assertEquals(listOf(tunnels), never.told(out), "$default")
        }
        assertEquals(emptyList(), never.told(SystemSources.None), "a VPN that is named is one")
        device.state.value = up(NetworkId.Link(NetworkKind.Other("en0"), 7))
        assertEquals(listOf(tunnels, ofWifi), never.told(SystemSources.None), "nothing is sent anywhere, so nothing goes around it")
        // The default network's kind is that of the address it sends from, and nobody says what the other one is.
        device.state.value = up(NetworkId.KindOnly(NetworkKind.Wifi))
        assertEquals(listOf(tunnels), on(device, onlyWifi, BindingPlatform.None).told(out))
        assertEquals(emptyList(), on(device, onlyMobile, BindingPlatform.None).told(out))
    }

    private companion object {
        const val VPN_HANDLE = 9L

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}
