@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_GETFD
import platform.posix._SC_OPEN_MAX
import platform.posix.fcntl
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

/** The operating system threads of this process now, each by its name (empty where it has none). */
internal expect fun processThreads(): List<String>

private const val DESCRIPTORS_LOOKED_AT = 1 shl 16
