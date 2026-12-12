@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.linux.RLIMIT_NOFILE
import platform.linux.getrlimit
import platform.linux.rlimit
import platform.linux.setrlimit
import platform.posix.errno

/** The kernel's default `fs.nr_open`, the most a soft limit can name when the hard limit is unlimited. */
private const val NR_OPEN_DEFAULT = 1_048_576L

/** `RLIM_INFINITY` is all ones; read as a signed value anything past this is it. */
private const val UNLIMITED = Long.MAX_VALUE

/** `RLIMIT_NOFILE`'s soft limit raised to its hard limit (Kotlin/Native's `platform.posix` has no `getrlimit` on Linux). */
internal actual fun raiseDescriptorLimit(): DescriptorRaise =
    memScoped {
        val now = alloc<rlimit>()
        if (getrlimit(RLIMIT_NOFILE, now.ptr) != 0) return@memScoped DescriptorRaise.Refused(errno)
        val soft = now.rlim_cur.toLong()
        val target = raisedSoftLimit(soft, ceilingOf(now.rlim_max), NR_OPEN_DEFAULT) ?: return@memScoped DescriptorRaise.AtCeiling(soft)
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
