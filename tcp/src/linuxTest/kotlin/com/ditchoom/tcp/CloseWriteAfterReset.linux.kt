@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import kotlin.time.Duration.Companion.seconds

/**
 * The reset is on its way until the kernel has taken this socket out of its tables (tcp_done unhashes it as it enters TCP_CLOSE): wait for
 * that, not for a time.
 */
internal actual suspend fun awaitResetLanded(
    client: TcpConnection,
    clientPort: Int,
) {
    withTimeout(30.seconds) { while (kernelStillListens(clientPort)) yield() }
}

/** Whether `/proc/net/tcp` still lists a socket on local [port]: one that has received a reset is no longer hashed there. */
private fun kernelStillListens(port: Int): Boolean {
    val file = fopen("/proc/net/tcp", "r") ?: error("cannot read /proc/net/tcp")
    try {
        memScoped {
            val line = allocArray<kotlinx.cinterop.ByteVar>(512)
            val suffix = ":" + port.toString(16).uppercase().padStart(4, '0')
            while (fgets(line, 512, file) != null) {
                val fields = line.toKString().trim().split(Regex("\\s+"))
                if (fields.size > 3 && fields[1].endsWith(suffix)) return true
            }
        }
    } finally {
        fclose(file)
    }
    return false
}
