package com.ditchoom.network

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit tests for [androidLinkAddresses], the named network's `LinkProperties` addresses → [LinkAddresses]. */
class AndroidLinkAddressesTests {
    private fun address(literal: String) = (IpAddress.parse(literal) as IpParse.Parsed).address.asLinkAddress()

    @Test
    fun theNamedNetworkCarriesItsLinkAddresses() {
        val cellular = NetworkId.Link(NetworkKind.Cellular, 432_902_426_637L)
        assertEquals(
            LinkAddresses.Reported(mapOf(cellular to setOf(address("198.51.100.30"), address("2001:db8:f:6e13::41")))),
            androidLinkAddresses(listOf(cellular to listOf("198.51.100.30", "2001:db8:f:6e13::41", "not-an-address"))),
        )
    }

    @Test
    fun anUnidentifiedNetworkIsNoLink() {
        assertEquals(LinkAddresses.Reported(emptyMap()), androidLinkAddresses(listOf(NetworkId.Unidentified to listOf("192.0.2.6"))))
    }
}
