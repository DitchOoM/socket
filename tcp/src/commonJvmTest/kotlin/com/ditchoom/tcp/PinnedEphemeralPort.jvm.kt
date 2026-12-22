package com.ditchoom.tcp

import java.io.File

internal actual fun pinnedEphemeralPort(): Int? =
    try {
        File("/proc/sys/net/ipv4/ip_local_port_range").readText().trim().split(Regex("\\s+")).let { range ->
            range.firstOrNull()?.toIntOrNull()?.takeIf { range.size == 2 && range[1].toIntOrNull() == it }
        }
    } catch (e: java.io.IOException) {
        null // no such file: not Linux
    }
