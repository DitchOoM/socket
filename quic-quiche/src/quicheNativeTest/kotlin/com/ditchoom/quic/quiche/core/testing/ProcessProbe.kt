@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.F_GETFD
import platform.posix.SOL_SOCKET
import platform.posix.SO_TYPE
import platform.posix._SC_OPEN_MAX
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.socklen_tVar
import platform.posix.sysconf

/**
 * The descriptors open in this process now, by number: each one `fcntl` answers below the descriptor limit.
 *
 * The limit comes from `sysconf(_SC_OPEN_MAX)`, the soft `RLIMIT_NOFILE` on Linux and Darwin alike: Kotlin/Native's
 * Linux posix bindings have no `getrlimit`. An indeterminate limit (-1) scans [DESCRIPTORS_LOOKED_AT].
 */
internal fun openDescriptors(): Set<Int> {
    val openMax = sysconf(_SC_OPEN_MAX)
    val limit = if (openMax < 0) DESCRIPTORS_LOOKED_AT else minOf(openMax, DESCRIPTORS_LOOKED_AT.toLong()).toInt()
    return (0 until limit).filterTo(HashSet()) { fcntl(it, F_GETFD) != -1 }
}

/** One operating system thread: [id] is its own while it lives, [name] is empty where it has none. */
internal data class ProcessThread(
    val id: ULong,
    val name: String,
)

/** The operating system threads of this process now. */
internal expect fun processThreads(): List<ProcessThread>

private const val DESCRIPTORS_LOOKED_AT = 1 shl 16

/** The descriptors of [descriptors] that are sockets: `SO_TYPE` answers on a socket, and fails (not a socket) on a poller. */
internal fun socketsAmong(descriptors: Set<Int>): Set<Int> =
    descriptors.filterTo(HashSet()) { fd ->
        memScoped {
            val type = alloc<IntVar>()
            val size = alloc<socklen_tVar>()
            size.value = sizeOf<IntVar>().convert()
            getsockopt(fd, SOL_SOCKET, SO_TYPE, type.ptr, size.ptr) == 0
        }
    }
