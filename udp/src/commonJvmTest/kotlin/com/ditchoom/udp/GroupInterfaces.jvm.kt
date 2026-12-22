@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Via
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

internal fun interfacesFor(stack: GroupStack): List<Via> =
    NetworkInterface
        .getNetworkInterfaces()
        .asSequence()
        .filter { it.isUp && (it.isLoopback || it.supportsMulticast()) }
        .filter { nif -> nif.inetAddresses.asSequence().any { if (stack == GroupStack.V4) it is Inet4Address else it is Inet6Address } }
        .sortedByDescending { it.isLoopback }
        .map { Via.of(InterfaceIndex(it.index.toLong())) }
        .toList()

internal class JdkGroupLinkTests : GroupLinkContract() {
    override val engine = JdkDatagramEngine(linkTestFactory)

    override val loopbackOf =
        with(System.getProperty("os.name").lowercase()) {
            when {
                contains("linux") -> LoopbackDevice.LoopsByItself
                startsWith("windows") -> LoopbackDevice.TheHearerDecides
                else -> LoopbackDevice.ObeysTheSender
            }
        }

    override fun groupInterfaces(stack: GroupStack) = interfacesFor(stack)
}

internal class JdkLinkFactsTests : LinkFactsContract() {
    override val engine = JdkDatagramEngine(linkTestFactory)
}
