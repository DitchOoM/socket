package com.ditchoom.quic.quiche.replay.conditions

import java.io.File

/**
 * The UDP sockets this process holds open, read from the kernel: each as its local address and port. Linux only
 * ([available]); there `/proc` names every descriptor and every UDP socket by inode, so nothing the process closed is
 * counted and nothing it leaked is missed, whoever opened it.
 */
internal object OpenUdpSockets {
    val available: Boolean = File("/proc/net/udp").canRead() && File("/proc/self/fd").isDirectory

    /** The local address of each open UDP socket of this process, as the kernel prints it (hex address, then port). */
    fun now(): List<String> {
        val mine =
            File("/proc/self/fd")
                .listFiles()
                .orEmpty()
                .mapNotNull {
                    runCatching {
                        java.nio.file.Files
                            .readSymbolicLink(it.toPath())
                            .toString()
                    }.getOrNull()
                }.filter { it.startsWith("socket:[") }
                .map { it.removePrefix("socket:[").removeSuffix("]") }
                .toSet()
        return listOf("/proc/net/udp", "/proc/net/udp6").flatMap { table ->
            File(table)
                .readLines()
                .drop(1)
                .map { it.trim().split(Regex("\\s+")) }
                .filter { it.size > 9 && it[9] in mine }
                .map { "$table ${it[1]}" }
        }
    }
}
