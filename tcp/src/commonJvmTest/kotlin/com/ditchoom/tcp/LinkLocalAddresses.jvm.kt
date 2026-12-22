package com.ditchoom.tcp

import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * The link-local addresses a plain JDK socket can listen on and reach itself over: a tunnel's (utun) is listed and never answers, an
 * address that cannot be reached with no library code in the way is no evidence about the library. Loopback's first.
 */
internal actual fun linkLocalAddressesWithZones(): List<String> = reachable

private val reachable: List<String> by lazy {
    NetworkInterface
        .getNetworkInterfaces()
        ?.toList()
        .orEmpty()
        .filter { it.isUp }
        .sortedByDescending { it.isLoopback }
        .flatMap { nic ->
            nic.inetAddresses
                .toList()
                .filterIsInstance<Inet6Address>()
                .filter { it.isLinkLocalAddress }
                .map { it.hostAddress.substringBefore('%') + "%" + nic.name }
        }.filter { selfReachable(it) }
}

private fun selfReachable(text: String): Boolean =
    try {
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(InetAddress.getByName(text), 0))
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(text), server.localPort), 500) }
        }
        true
        // swallowed-cause-ok: an address a plain socket cannot reach is left out of the list; the reason is not needed
    } catch (_: Exception) {
        false
    }

internal actual fun interfaceIndex(name: String): Int = NetworkInterface.getByName(name).index
