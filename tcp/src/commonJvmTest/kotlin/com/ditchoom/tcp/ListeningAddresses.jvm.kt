package com.ditchoom.tcp

import java.net.DatagramSocket
import java.net.InetAddress

private fun outputOf(vararg command: String): List<String> =
    try {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.inputStream
            .bufferedReader()
            .readLines()
            .also { process.waitFor() }
    } catch (_: Exception) {
        // swallowed-cause-ok: a missing tool or socket means the platform cannot say; the caller then skips
        emptyList()
    }

internal actual fun listeningLocalAddresses(port: Int): List<String>? {
    val pid = ProcessHandle.current().pid()
    val lsof = outputOf("lsof", "-nP", "-a", "-p", "$pid", "-iTCP:$port", "-sTCP:LISTEN", "-Fn").filter { it.startsWith("n") }
    if (lsof.isNotEmpty()) return lsof.map { it.removePrefix("n").substringBeforeLast(":") }
    val ss = outputOf("ss", "-Hltn", "sport = :$port")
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

internal actual fun lanAddress(): String? =
    try {
        DatagramSocket().use { socket ->
            socket.connect(InetAddress.getByName("192.0.2.1"), 9)
            socket.localAddress.hostAddress.takeIf { it != "0.0.0.0" && !it.startsWith("127.") }
        }
    } catch (_: Exception) {
        // swallowed-cause-ok: a missing tool or socket means the platform cannot say; the caller then skips
        null
    }
