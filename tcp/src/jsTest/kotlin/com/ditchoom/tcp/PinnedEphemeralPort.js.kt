package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.nodeModule

@OptIn(InternalSocketApi::class)
internal actual fun pinnedEphemeralPort(): Int? {
    if (!isNodeJs) return null
    val text =
        try {
            nodeModule("fs").readFileSync("/proc/sys/net/ipv4/ip_local_port_range", "utf8").unsafeCast<String>()
        } catch (e: Throwable) {
            println("no ephemeral range to read here: $e") // no such file: not Linux
            return null
        }
    val range = text.trim().split(Regex("\\s+"))
    return range.firstOrNull()?.toIntOrNull()?.takeIf { range.size == 2 && range[1].toIntOrNull() == it }
}
