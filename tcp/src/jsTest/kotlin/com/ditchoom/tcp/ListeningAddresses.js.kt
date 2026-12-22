@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.nodeModule

private fun outputOf(command: String): List<String> =
    try {
        val options = js("({encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore']})")
        nodeModule("child_process").execSync(command, options).unsafeCast<String>().lines()
    } catch (_: Throwable) {
        // swallowed-cause-ok: a missing tool means the platform cannot say; the caller then skips
        emptyList()
    }

internal actual fun listeningLocalAddresses(port: Int): List<String>? {
    if (!isNodeJs) return null
    val pid = js("process.pid").unsafeCast<Int>()
    val lsof = outputOf("lsof -nP -a -p $pid -iTCP:$port -sTCP:LISTEN -Fn").filter { it.startsWith("n") }
    if (lsof.isNotEmpty()) return lsof.map { it.removePrefix("n").substringBeforeLast(":") }
    val ss = outputOf("ss -Hltn 'sport = :$port'")
    return ss
        .map {
            it
                .trim()
                .split(Regex("\\s+"))
                .getOrElse(3) { "" }
                .substringBeforeLast(":")
        }.filter { it.isNotEmpty() }
        .ifEmpty { null }
}

internal actual fun lanAddress(): String? {
    if (!isNodeJs) return null
    val interfaces = nodeModule("os").networkInterfaces()
    val names = js("Object.keys")(interfaces).unsafeCast<Array<String>>()
    for (name in names) {
        val entries = interfaces[name].unsafeCast<Array<dynamic>>()
        for (entry in entries) {
            val isV4 = entry.family == "IPv4" || entry.family == 4
            if (isV4 && entry.internal != true) return entry.address.unsafeCast<String>()
        }
    }
    return null
}
