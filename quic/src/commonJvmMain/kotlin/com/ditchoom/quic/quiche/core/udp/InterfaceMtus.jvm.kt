package com.ditchoom.quic.quiche.core.udp

import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException

/** The JDK's interface table: [NetworkInterface.getMTU] of each interface that is up, once per address it has. */
internal actual fun scanInterfaceMtus(): List<InterfaceMtu> =
    try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp }.flatMap { nif ->
            val mtu = nif.mtu
            val reach = if (nif.isLoopback) InterfaceReach.Loopback else InterfaceReach.LeavesHost
            nif.inetAddresses.toList().map { InterfaceMtu(InetSocketAddress(it, 0).toPathKey(), mtu, reach) }
        }
    } catch (_: SocketException) {
        // The table cannot be read here (a sandbox, an interface that went away mid-read): options alone size datagrams.
        emptyList()
    }
