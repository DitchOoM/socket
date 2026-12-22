package com.ditchoom.tcp

import com.ditchoom.address.IpAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** libuv reads a zone as a name on unix and as a number on Windows: each form is handed over as the one it reads. */
class NodeZonesTests {
    private val listed = listOf(NodeInterface("en0", 10), NodeInterface("Wi-Fi", 24))

    private fun text(
        address: String,
        host: NodeHost,
    ) = assertIs<NodeAddress.Text>(nodeAddress(IpAddress(address), host) { listed }).text

    @Test
    fun aZoneIsHandedOverInTheFormTheSystemsLibuvReads() {
        assertEquals("fe80::1%en0", text("fe80::1%10", NodeHost.Other))
        assertEquals("fe80::1%en0", text("fe80::1%en0", NodeHost.Other))
        assertEquals("fe80::1%24", text("fe80::1%Wi-Fi", NodeHost.Windows))
        assertEquals("fe80::1%24", text("fe80::1%24", NodeHost.Windows))
    }

    @Test
    fun anAddressWithoutAZoneIsItselfAndAsksForNoInterfaces() {
        for (address in listOf("127.0.0.1", "::1", "fe80::1")) {
            val handed = nodeAddress(IpAddress(address), NodeHost.Other) { error("asked for the interfaces") }
            assertEquals(address, assertIs<NodeAddress.Text>(handed).text)
        }
    }

    @Test
    fun aZoneNoInterfaceHasIsMissingAndNoOtherAddressIs() {
        assertIs<NodeAddress.NoInterface>(nodeAddress(IpAddress("fe80::1%99"), NodeHost.Other) { listed })
        assertIs<NodeAddress.NoInterface>(nodeAddress(IpAddress("fe80::1%nosuch0"), NodeHost.Windows) { listed })
        for (missing in listOf("fe80::1%99", "fe80::1%nosuch0")) assertTrue(zoneIsMissing(IpAddress(missing), listed), missing)
        for (other in listOf(
            "fe80::1",
            "fe80::1%10",
            "fe80::1%en0",
            "192.0.2.1",
        )) {
            assertFalse(zoneIsMissing(IpAddress(other), listed), other)
        }
    }
}
