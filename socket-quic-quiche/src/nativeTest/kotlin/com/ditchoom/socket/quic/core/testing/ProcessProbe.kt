@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.quic.core.testing

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.F_GETFD
import platform.posix.RLIMIT_NOFILE
import platform.posix.fcntl
import platform.posix.getrlimit
import platform.posix.rlimit

/** The descriptors open in this process now, by number: each one `fcntl` answers below the descriptor limit. */
internal fun openDescriptors(): Set<Int> {
    val limit =
        memScoped {
            val r = alloc<rlimit>()
            check(getrlimit(RLIMIT_NOFILE, r.ptr) == 0) { "getrlimit failed" }
            minOf(r.rlim_cur, DESCRIPTORS_LOOKED_AT.toULong()).toInt()
        }
    return (0 until limit).filterTo(HashSet()) { fcntl(it, F_GETFD) != -1 }
}

/** The operating system threads of this process now, each by its name (empty where it has none). */
internal expect fun processThreads(): List<String>

private const val DESCRIPTORS_LOOKED_AT = 1 shl 16
