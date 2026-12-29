package com.ditchoom.network

import kotlin.test.Test
import kotlin.test.assertEquals

/** The one parser of the facts under `/sys/class/net/<iface>/`, which native Linux and a JVM on Linux both hand theirs to. */
class LinuxLinkKindsTest {
    @Test
    fun eachKernelFactIsItsKindAndWifiWinsOverTheEthernetTypeAWifiNicAlsoReports() {
        assertEquals(NetworkKind.Wifi, linuxLinkKindOf("wlan0", hasWireless = true, hasTunFlags = false, arphrdType = 1))
        assertEquals(NetworkKind.Vpn(), linuxLinkKindOf("tun0", hasWireless = false, hasTunFlags = true, arphrdType = ARPHRD_UNTOLD))
        assertEquals(NetworkKind.Cellular, linuxLinkKindOf("rmnet0", hasWireless = false, hasTunFlags = false, arphrdType = 1))
        assertEquals(NetworkKind.Ethernet, linuxLinkKindOf("eth0", hasWireless = false, hasTunFlags = false, arphrdType = 1))
        assertEquals(
            NetworkKind.Other("weird0"),
            linuxLinkKindOf("weird0", hasWireless = false, hasTunFlags = false, arphrdType = ARPHRD_UNTOLD),
        )
        assertEquals(NetworkKind.Other("lo"), linuxLinkKindOf("lo", hasWireless = false, hasTunFlags = false, arphrdType = 772))
    }

    @Test
    fun theTypeFileIsATextNumberOrNothing() {
        assertEquals(1, arphrdTypeOf("1\n"))
        assertEquals(772, arphrdTypeOf(" 772 "))
        assertEquals(ARPHRD_UNTOLD, arphrdTypeOf(""))
        assertEquals(ARPHRD_UNTOLD, arphrdTypeOf(""))
        assertEquals(ARPHRD_UNTOLD, arphrdTypeOf("ether"))
    }
}
