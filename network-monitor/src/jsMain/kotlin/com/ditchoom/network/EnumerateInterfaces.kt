package com.ditchoom.network

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.network.internal.isNodeJsRuntime
import com.ditchoom.network.internal.nodeModule

/**
 * JS actual for [platformNetworkInterfaces].
 *
 * - **Node.js**: `os.networkInterfaces()` — one [NetworkInterfaceInfo] per interface name, aggregating
 *   its address records. Node exposes no OS interface index, so [NetworkInterfaceInfo.index] is 0, and
 *   the kind is [NetworkKind.Other] (no link-kind API); loopback is derived from the `internal` flag.
 * - **Browser**: no interface list exists in a page — returns an empty list.
 */
internal actual fun platformNetworkInterfaces(): List<NetworkInterfaceInfo> {
    if (!isNodeJsRuntime) return emptyList()
    return try {
        val interfaces = nodeModule("os").networkInterfaces()
        val names: Array<String> = js("Object.keys")(interfaces) as Array<String>
        names.map { name ->
            val records = interfaces[name]
            val count = records.length as Int
            val addresses = mutableListOf<String>()
            var loopback = false
            for (i in 0 until count) {
                val record = records[i]
                val address = record.address as? String
                // Only a link-local address has a scope that is not 0: the interface's index, without which it names no link.
                val scoped = jsTypeOf(record.scopeid) == "number" && record.scopeid > 0
                if (address != null) addresses.add(if (scoped) "$address%${record.scopeid}" else address)
                if (record.internal as? Boolean == true) loopback = true
            }
            NetworkInterfaceInfo(
                name = name,
                index = InterfaceIndex(0L), // Node exposes no OS interface index
                kind = NetworkKind.Other(name),
                addresses = addressesOf(addresses),
                state = interfaceStateOf(up = true, loopback), // Node lists only interfaces that are up
            )
        }
    } catch (_: Throwable) {
        emptyList()
    }
}
