@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.RLIMIT_NOFILE
import platform.posix.RLIM_INFINITY
import platform.posix.getrlimit
import platform.posix.rlimit

internal actual fun readDescriptorLimit(): DescriptorLimit =
    memScoped {
        val limit = alloc<rlimit>()
        when {
            getrlimit(RLIMIT_NOFILE, limit.ptr) != 0 -> DescriptorLimit.Unreadable
            limit.rlim_cur == RLIM_INFINITY -> DescriptorLimit.Unreadable
            else -> DescriptorLimit.Soft(limit.rlim_cur.toLong())
        }
    }

internal actual fun platformEmfile(): Int = EMFILE

internal actual fun platformEnfile(): Int = ENFILE
