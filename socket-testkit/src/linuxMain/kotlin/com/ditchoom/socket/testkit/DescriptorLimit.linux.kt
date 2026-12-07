@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.testkit

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.linux.RLIMIT_NOFILE
import platform.linux.getrlimit
import platform.linux.rlimit
import platform.linux.setrlimit

internal actual fun softLimit(): ULong =
    memScoped {
        val now = alloc<rlimit>()
        check(getrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "getrlimit failed" }
        now.rlim_cur.convert()
    }

internal actual fun setSoftLimit(value: ULong) {
    memScoped {
        val now = alloc<rlimit>()
        check(getrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "getrlimit failed" }
        now.rlim_cur = value.convert()
        check(setrlimit(RLIMIT_NOFILE, now.ptr) == 0) { "setrlimit($value) failed" }
    }
}
