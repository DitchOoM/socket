@file:OptIn(InternalAddressApi::class)

package com.ditchoom.address

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a choice of networks says of each network a device can have. */
class AllowedNetworksTests {
    private val address = IpAddress("192.0.2.7")

    private fun network(
        carriedBy: CarriedBy,
        name: String = "if0",
    ) = NetworkTraits(carriedBy, InterfaceNamed.As(InterfaceName(name)), setOf(address))

    private val wifi = network(CarriedBy.Kinds(InterfaceKind.Wifi))
    private val cellular = network(CarriedBy.Kinds(InterfaceKind.Cellular))
    private val vpnOverWifi = network(CarriedBy.Kinds(InterfaceKind.Wifi), "tun0")
    private val vpnOverBoth = network(CarriedBy.Kinds(InterfaceKind.Wifi, setOf(InterfaceKind.Cellular)), "tun0")
    private val bridge = network(CarriedBy.AnotherKind, "docker0")
    private val untold = network(CarriedBy.Untold, "eth1")

    private fun AllowedNetworks.verdicts() =
        listOf(wifi, cellular, vpnOverWifi, vpnOverBoth, bridge, untold).map { verdictOn(it).name.first() }.joinToString("")

    @Test
    fun aChoiceByKindGoesByWhatCarriesATunnelAndNeverGuesses() {
        assertEquals("AAAAAA", AllowedNetworks.All.verdicts())
        assertEquals("AFAFFK", AllowedNetworks.only(InterfaceKind.Wifi).verdicts())
        assertEquals("AFAFFK", AllowedNetworks.only(InterfaceKind.Wifi, InterfaceKind.Wired).verdicts())
        assertEquals("AFAFAK", AllowedNetworks.allBut(InterfaceKind.Cellular).verdicts())
    }

    @Test
    fun aNameOrAnAddressIsThatInterfaceWhateverItsKind() {
        assertEquals("FFAAFF", AllowedNetworks.only(InterfaceName("tun0")).verdicts())
        assertEquals("FFFFFA", AllowedNetworks.only(InterfaceName("eth1")).verdicts())
        assertEquals("AAAAFA", AllowedNetworks.allBut(InterfaceName("docker0")).verdicts())
        assertEquals("AAAAAA", AllowedNetworks.only(InterfaceHolding(address)).verdicts())
        assertEquals("FFFFFF", AllowedNetworks.only(InterfaceHolding(IpAddress("192.0.2.8"))).verdicts())
    }

    @Test
    fun aNameAndAKindTogetherAllowWhatEitherFits() =
        assertEquals("AFAFFA", AllowedNetworks.only(InterfaceKind.Wifi, InterfaceName("eth1")).verdicts())

    @Test
    fun aNameThatIsNotKnownIsToldAsThat() {
        val unnamed = NetworkTraits(CarriedBy.Kinds(InterfaceKind.Wifi), InterfaceNamed.Untold, setOf(address))
        val eth1 = InterfaceName("eth1")
        assertEquals(NetworkVerdict.NameUntold, AllowedNetworks.only(eth1).verdictOn(unnamed))
        assertEquals(NetworkVerdict.NameUntold, AllowedNetworks.allBut(eth1).verdictOn(unnamed))
        assertEquals(NetworkVerdict.Allowed, AllowedNetworks.only(eth1, InterfaceKind.Wifi).verdictOn(unnamed))
        assertEquals(NetworkVerdict.Forbidden, AllowedNetworks.allBut(eth1, InterfaceKind.Wifi).verdictOn(unnamed))
        assertEquals(NetworkVerdict.Allowed, AllowedNetworks.only(InterfaceHolding(address)).verdictOn(unnamed))
    }

    @Test
    fun theSameChoiceIsEqualInAnyOrder() =
        assertEquals(
            AllowedNetworks.only(InterfaceKind.Wifi, InterfaceKind.Wired),
            AllowedNetworks.only(InterfaceKind.Wired, InterfaceKind.Wifi),
        )
}
