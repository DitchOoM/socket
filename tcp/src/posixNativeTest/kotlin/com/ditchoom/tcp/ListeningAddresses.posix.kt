@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.fgets
import platform.posix.getpid
import platform.posix.pclose
import platform.posix.popen

private fun outputOf(command: String): List<String> {
    val pipe = popen(command, "r") ?: return emptyList()
    val lines = mutableListOf<String>()
    memScoped {
        val buffer = allocArray<kotlinx.cinterop.ByteVar>(512)
        while (fgets(buffer, 512, pipe) != null) lines += buffer.toKString().trimEnd()
    }
    pclose(pipe)
    return lines
}

/** lsof where there is one (macOS), else ss; this process only where the tool can say, else any process's listener on the port. */
internal actual fun listeningLocalAddresses(port: Int): List<String>? {
    val lsof = outputOf("lsof -nP -a -p ${getpid()} -iTCP:$port -sTCP:LISTEN -Fn 2>/dev/null").filter { it.startsWith("n") }
    if (lsof.isNotEmpty()) return lsof.map { it.removePrefix("n").substringBeforeLast(":") }
    val ss = outputOf("ss -Hltn 'sport = :$port' 2>/dev/null")
    return ss
        .map {
            it
                .trim()
                .split(
                    Regex("\\s+"),
                ).getOrElse(3) { "" }
                .substringBeforeLast(":")
        }.filter { it.isNotEmpty() }
        .ifEmpty { null }
}

/** This machine's address on its first network interface that is not loopback, as the system's own tools print it. */
internal actual fun lanAddress(): String? =
    outputOf(
        "ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || hostname -I 2>/dev/null | cut -d' ' -f1",
    ).firstOrNull { it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && !it.startsWith("127.") }
