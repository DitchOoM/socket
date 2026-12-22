package com.ditchoom.tcp

import java.net.Inet6Address
import java.net.NetworkInterface

internal actual fun linkLocalAddressesWithZones(): List<String> =
    NetworkInterface
        .getNetworkInterfaces()
        ?.toList()
        .orEmpty()
        .filter { it.isUp }
        .flatMap { nic ->
            nic.inetAddresses
                .toList()
                .filterIsInstance<Inet6Address>()
                .filter { it.isLinkLocalAddress }
                .map { it.hostAddress.substringBefore('%') + "%" + nic.name }
        }

internal actual fun interfaceIndex(name: String): Int = NetworkInterface.getByName(name).index
