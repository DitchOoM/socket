package com.ditchoom.testkit.osnet

import com.ditchoom.transport.trace.net.TracedInternetAccess
import com.ditchoom.transport.trace.net.TracedNetworkId
import com.ditchoom.transport.trace.net.TracedNetworkKind
import com.ditchoom.transport.trace.net.TracedNetworkState
import com.ditchoom.transport.trace.osnet.OsLink
import com.ditchoom.transport.trace.osnet.OsNetworkFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class NetworkLabelTests {
    private fun up(kind: TracedNetworkKind) = TracedNetworkState.Routable(TracedNetworkId.Link(kind, 13), TracedInternetAccess.Unobserved)

    private fun facts(
        kind: TracedNetworkKind,
        vararg links: OsLink,
    ) = OsNetworkFacts(up(kind), OsNetworkFixtures.iosWifiWithCellularIdle.cellular, links.toList())

    private val wifi = TracedNetworkKind.Wifi

    private fun en0(vararg address: String) = OsLink("en0", address.toList())

    private val pdp = OsLink("pdp_ip0", listOf("100.64.77.103", "fe80::1", "2001:db8:b0ad:515b:9b:e1da:2248:eddb"))

    @Test
    fun theLabelNamesTheLinkThatCarriesTrafficNotTheOneThatMerelyHasAnAddress() {
        // On cellular with Wi-Fi associated but not carrying: the label is the cellular one.
        val label = NetworkLabel("s").of(facts(TracedNetworkKind.Cellular, en0("10.174.189.136"), pdp))
        assertEquals("cell/cgnat/-", label.text)
        assertEquals("v4+v6", label.families)
    }

    @Test
    fun aWifiGetsATokenThatTellsOneSubnetFromAnotherAndStaysTheSameWhenTheHostAddressChanges() {
        val labels = NetworkLabel("s")
        val a = labels.of(facts(wifi, en0("100.64.10.87", "fe80::1")))
        val b = labels.of(facts(wifi, en0("192.168.4.20")))
        val aAgain = labels.of(facts(wifi, en0("100.64.10.9", "fe80::1")))
        assertEquals("cgnat", a.ipv4)
        assertEquals("private", b.ipv4)
        assertNotEquals(a.token, b.token)
        assertEquals(a.token, aAgain.token)
        assertEquals(6, a.token.length)
    }

    @Test
    fun theTokenIsPerInstallAndNeverContainsTheSubnet() {
        val one = NetworkLabel("one").of(facts(wifi, en0("192.168.4.20")))
        val two = NetworkLabel("two").of(facts(wifi, en0("192.168.4.20")))
        assertNotEquals(one.token, two.token)
        assertFalse(one.text.contains("192") || one.text.contains("168"), one.text)
    }

    @Test
    fun aWifiWithOnlyIpv6IsLabelledBySubnetToo() {
        val label = NetworkLabel("s").of(facts(wifi, en0("2001:db8:90:f171:1c66:7b73:19a9:9e8e", "fe80::1")))
        assertEquals("none", label.ipv4)
        assertEquals("v6", label.families)
        assertTrue(label.token != "-")
    }

    @Test
    fun noLinkAndNoNetworkAreNamedNotGuessed() {
        assertEquals("offline/none/-", NetworkLabel("s").of(OsNetworkFixtures.airplaneMode).text)
        assertEquals("wifi/none/-", NetworkLabel("s").of(facts(wifi)).text)
    }
}
