package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey

/** The headers ahead of a UDP payload: 20 bytes of IPv4 or 40 of IPv6, and 8 of UDP. */
internal const val UDP_IPV4_HEADERS = 28
internal const val UDP_IPV6_HEADERS = 48

/** Whether an interface's datagrams stay on the host. */
internal enum class InterfaceReach {
    Loopback,
    LeavesHost,
}

/** One address of an interface that is up, with the interface's MTU. [address]'s port is 0. */
internal class InterfaceMtu(
    val address: PathKey,
    val mtu: Int,
    val reach: InterfaceReach,
)

/** The addresses of the host's interfaces that are up, each with its interface's MTU; none where the table cannot be read. */
internal expect fun scanInterfaceMtus(): List<InterfaceMtu>
