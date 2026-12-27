@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.network

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.networkmonitor.nw.nm_enumerate_interfaces

/**
 * Apple actual for [platformNetworkInterfaces].
 *
 * The `getifaddrs` scan itself lives in the C helper `nm_enumerate_interfaces` (see
 * `nm_network_helpers.h`) because `getifaddrs` / `struct ifaddrs` are **not** exposed by `platform.posix` on
 * Apple Kotlin/Native — only scalars and strings cross back into Kotlin (the same block-callback shape
 * `AppleNetworkMonitor` uses for `NWPathMonitor`). The callback fires synchronously once per
 * (interface, address) record, so each interface's fields are accumulated into ONE builder keyed by
 * name (no parallel maps to drift out of sync). [NetworkKind] is [NetworkKind.Other] — a raw
 * `getifaddrs` scan cannot classify link type (only the primary-path `AppleNetworkMonitor` gets a
 * semantic kind, from `NWPathMonitor`).
 */
internal actual fun platformNetworkInterfaces(): List<NetworkInterfaceInfo> {
    val byName = LinkedHashMap<String, InterfaceAccumulator>()

    nm_enumerate_interfaces { name, index, isUp, isLoopback, address ->
        if (!name.isNullOrEmpty()) {
            val acc =
                byName.getOrPut(name) {
                    InterfaceAccumulator(
                        NetworkInterfaceInfo(
                            name = name,
                            index = InterfaceIndex(index.toLong()),
                            kind = NetworkKind.Other(name),
                            addresses = emptyList(),
                            isUp = isUp != 0,
                            isLoopback = isLoopback != 0,
                        ),
                    )
                }
            if (!address.isNullOrEmpty()) acc.addresses.add(address)
        }
    }

    return byName.values.map { it.toInfo() }
}

/** Mutable per-interface record built up across the C `getifaddrs` callback (see [platformNetworkInterfaces]). */
private class InterfaceAccumulator(
    private val base: NetworkInterfaceInfo,
) {
    val addresses = mutableListOf<String>()

    fun toInfo() = NetworkInterfaceInfo(base.name, base.index, base.kind, addresses.toList(), base.isUp, base.isLoopback)
}
