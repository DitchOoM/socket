@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen

internal actual fun pinnedEphemeralPort(): Int? {
    val file = fopen("/proc/sys/net/ipv4/ip_local_port_range", "r") ?: return null // no such file: not Linux
    val text =
        memScoped {
            val buffer = allocArray<ByteVar>(128)
            try {
                if (fgets(buffer, 128, file) != null) buffer.toKString() else ""
            } finally {
                fclose(file)
            }
        }
    val range = text.trim().split(Regex("\\s+"))
    return range.firstOrNull()?.toIntOrNull()?.takeIf { range.size == 2 && range[1].toIntOrNull() == it }
}
