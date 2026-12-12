@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.RLIMIT_NOFILE
import platform.posix.errno
import platform.posix.getrlimit
import platform.posix.rlimit
import platform.posix.setrlimit

/**
 * `OPEN_MAX` of `<sys/syslimits.h>`: Darwin often leaves the hard limit unlimited and refuses a soft limit above
 * `kern.maxfilesperproc`, so the soft limit is capped here, as the JDK's `MaxFDLimit` caps it. (`sysctl` is not bound in
 * Kotlin/Native's `platform.posix`, and this is the number the JDK, and so every JVM server on the machine, already runs at.)
 */
private const val OPEN_MAX = 10_240L

/** `RLIM_INFINITY` on Darwin is `0x7fffffffffffffff`. */
private const val UNLIMITED = Long.MAX_VALUE

/** `RLIMIT_NOFILE`'s soft limit raised to its hard limit, but no higher than [OPEN_MAX]. */
internal actual fun raiseDescriptorLimit(): DescriptorRaise =
    memScoped {
        val now = alloc<rlimit>()
        if (getrlimit(RLIMIT_NOFILE, now.ptr) != 0) return@memScoped DescriptorRaise.Refused(errno)
        val soft = now.rlim_cur.toLong()
        val target = raisedSoftLimit(soft, ceilingOf(now.rlim_max), OPEN_MAX) ?: return@memScoped DescriptorRaise.AtCeiling(soft)
        now.rlim_cur = target.convert()
        if (setrlimit(RLIMIT_NOFILE, now.ptr) != 0) DescriptorRaise.Refused(errno) else DescriptorRaise.Raised(soft, target)
    }

@InternalSocketApi
actual fun readDescriptorCeiling(): DescriptorCeiling =
    memScoped {
        val now = alloc<rlimit>()
        if (getrlimit(RLIMIT_NOFILE, now.ptr) != 0) DescriptorCeiling.Unreadable else ceilingOf(now.rlim_max)
    }

private fun ceilingOf(hard: ULong): DescriptorCeiling {
    val signed = hard.toLong()
    return if (signed < 0 || signed >= UNLIMITED) DescriptorCeiling.Unlimited else DescriptorCeiling.Bounded(signed)
}
