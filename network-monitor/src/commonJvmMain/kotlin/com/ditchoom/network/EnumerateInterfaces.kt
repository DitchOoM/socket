package com.ditchoom.network

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.network.internal.flagOrGone
import com.ditchoom.network.internal.interfaceKindOf
import java.net.NetworkInterface

/**
 * JVM/Android actual for [platformNetworkInterfaces], from [NetworkInterface.getNetworkInterfaces].
 * Kind is what [interfaceKindOf] tells (a JVM on Linux reads `/sys/class/net`), else [NetworkKind.Other]: a raw JDK interface scan cannot classify link type.
 */
internal actual fun platformNetworkInterfaces(): List<NetworkInterfaceInfo> =
    try {
        NetworkInterface
            .getNetworkInterfaces()
            ?.asSequence()
            ?.map { nif ->
                val idx = nif.index
                NetworkInterfaceInfo(
                    name = nif.name,
                    index = InterfaceIndex(if (idx >= 0) idx.toLong() else nif.name.hashCode().toLong()),
                    kind = interfaceKindOf(nif.name),
                    addresses =
                        addressesOf(
                            nif.inetAddresses
                                .asSequence()
                                .mapNotNull { it.hostAddress }
                                .asIterable(),
                        ),
                    state = interfaceStateOf(up = flagOrGone { nif.isUp }, loopback = flagOrGone { nif.isLoopback }),
                )
            }?.toList()
            ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
