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

    /** systemd names a modem by where it is plugged in, and the type it reports is Ethernet's: taken for a cable, it would carry what was to stay off mobile data. */
    @Test
    fun aModemIsCellularByTheNameSystemdGivesItToo() {
        for (name in listOf("wwan0", "wwp0s20f0u6", "wws4", "wwx028037ec0200")) {
            assertEquals(NetworkKind.Cellular, linuxLinkKindOf(name, hasWireless = false, hasTunFlags = false, arphrdType = 1), name)
        }
    }

    /** A `ppp` link is a modem's, a DSL line's or a VPN's (L2TP, PPTP), and the kernel does not say which: so nor is it told here. */
    @Test
    fun aPppLinkIsOfNoToldKind() {
        assertEquals(NetworkKind.Other("ppp0"), linuxLinkKindOf("ppp0", hasWireless = false, hasTunFlags = false, arphrdType = 512))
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
