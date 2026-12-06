@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.stat

internal actual fun modifiedMillis(path: String): Long =
    memScoped {
        val info = alloc<stat>()
        if (stat(path, info.ptr) != 0) return -1L
        info.st_mtimespec.tv_sec * 1000L + info.st_mtimespec.tv_nsec / 1_000_000L
    }
