package com.ditchoom.network

/**
 * What kind of network a Linux interface is, from the facts the kernel keeps under `/sys/class/net/<iface>/`. The one parser for every
 * platform that reads them: Kotlin/Native Linux reads the files with POSIX calls and a JVM with `java.io.File`, and both hand the facts
 * here, so an ICE host candidate, the primary link and a `AllowedNetworks.only(InterfaceKind.Wifi)` on a JVM agree with each other.
 *
 * A `wireless` or `phy80211` entry ([hasWireless]) is [NetworkKind.Wifi]; a `tun_flags` entry ([hasTunFlags]) is [NetworkKind.Vpn]; a
 * `wwan`, `rmnet` or `ppp` name is [NetworkKind.Cellular]; ARPHRD type 1 ([arphrdType], `ARPHRD_ETHER`) is [NetworkKind.Ethernet]; else
 * the diagnostic [NetworkKind.Other], which an allowed-networks choice reads as a kind that is not told. Wi-Fi wins over the Ethernet type
 * (a Wi-Fi NIC reports `ARPHRD_ETHER` too), and the tunnel check precedes the cellular name check.
 */
internal fun linuxLinkKindOf(
    iface: String,
    hasWireless: Boolean,
    hasTunFlags: Boolean,
    arphrdType: Int,
): NetworkKind =
    when {
        hasWireless -> NetworkKind.Wifi
        hasTunFlags -> NetworkKind.Vpn()
        iface.startsWith("wwan") || iface.startsWith("rmnet") || iface.startsWith("ppp") -> NetworkKind.Cellular
        arphrdType == ARPHRD_ETHER_TYPE -> NetworkKind.Ethernet
        else -> NetworkKind.Other(iface)
    }

/** The ARPHRD type that `/sys/class/net/<iface>/type` holds as text (`1\n`), or [ARPHRD_UNTOLD] when the file is unreadable (the empty text) or not a number. */
internal fun arphrdTypeOf(sysfsTypeText: String): Int = sysfsTypeText.trim()?.toIntOrNull() ?: ARPHRD_UNTOLD

/** No ARPHRD type: the kernel's own are never negative. */
internal const val ARPHRD_UNTOLD = -1

/** `ARPHRD_ETHER` of `<linux/if_arp.h>`: a frozen kernel constant. */
internal const val ARPHRD_ETHER_TYPE = 1
