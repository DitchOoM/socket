package com.ditchoom.quic.quiche

import java.io.File

/**
 * What the Linux kernel says of the UDP socket bound to a port: its receive queue now and the datagrams it dropped because the
 * queue was full (`/proc/net/udp`, `/proc/net/udp6`). A test that fails because one datagram never arrived names the socket that
 * lost it. Other kernels have no such table: the answer says so.
 */
internal object UdpSocketDrops {
    fun of(port: Int): String {
        val tables = listOf(File("/proc/net/udp"), File("/proc/net/udp6")).filter { it.canRead() }
        if (tables.isEmpty()) return "kernel table of UDP sockets: not readable on this system\n"
        val hex = "%04X".format(port)
        val lines = ArrayList<String>()
        for (table in tables) {
            for (row in table.readLines().drop(1)) {
                // sl local_address rem_address st tx_queue:rx_queue tr:tm->when retrnsmt uid timeout inode ref pointer drops
                val fields = row.trim().split(Regex("\\s+"))
                if (fields.size < FIELDS || fields[1].substringAfter(':') != hex) continue
                val (tx, rx) = fields[4].split(':')
                lines +=
                    "  ${table.name} ${fields[1]} -> ${fields[2]}: send queue ${tx.toLong(HEX)} B, " +
                    "receive queue ${rx.toLong(HEX)} B, dropped for a full receive queue ${fields.last()}"
            }
        }
        val found = lines.ifEmpty { listOf("  no socket bound to it") }
        return "kernel's view of the UDP socket on port $port:\n" + found.joinToString("\n") + "\n"
    }

    private const val FIELDS = 13
    private const val HEX = 16
}
