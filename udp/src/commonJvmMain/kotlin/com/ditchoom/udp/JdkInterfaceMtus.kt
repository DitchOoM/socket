@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** The interface table as the JDK gives it, shared by every JDK engine of the process: it is the host's, and slow to read. */
internal val jdkInterfaceLimits = InterfaceLimits(::readJdkInterfaceMtus)

/** One enumeration of the JDK's. An interface that goes away meanwhile is left out. */
internal fun readJdkInterfaceMtus(): InterfaceMtus {
    val table = InterfaceMtus()
    val interfaces =
        try {
            NetworkInterface.getNetworkInterfaces()
        } catch (unlisted: IOException) {
            return table
        }
    // Null on Android and older JDKs where the host has none.
    for (at in interfaces ?: return table) {
        val addresses = at.inetAddresses
        if (!addresses.hasMoreElements()) continue
        try {
            if (!at.isUp) continue
            val mtu = at.mtu
            for (address in addresses) table.put(InetSocketAddress(address, 0).toPeerKey(), mtu)
        } catch (gone: IOException) {
            continue
        }
    }
    return table
}
