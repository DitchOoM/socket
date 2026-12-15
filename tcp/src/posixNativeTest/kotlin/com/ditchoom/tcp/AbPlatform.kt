@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.CLOCK_PROCESS_CPUTIME_ID
import platform.posix.clock_gettime
import platform.posix.getenv
import platform.posix.timespec

internal actual fun abEnv(name: String): String? = getenv(name)?.toKString()

internal actual fun abProcessCpuNanos(): Long =
    memScoped {
        val now = alloc<timespec>()
        clock_gettime(CLOCK_PROCESS_CPUTIME_ID.convert(), now.ptr)
        now.tv_sec * 1_000_000_000L + now.tv_nsec
    }
