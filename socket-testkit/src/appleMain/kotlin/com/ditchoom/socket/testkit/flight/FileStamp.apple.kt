@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.stat

internal actual fun fileStamp(path: String): FileStamp =
    memScoped {
        val info = alloc<stat>()
        if (stat(path, info.ptr) != 0) return FileStamp.Missing
        FileStamp.Present(info.st_mtimespec.tv_sec * 1000L + info.st_mtimespec.tv_nsec / 1_000_000L, info.st_size)
    }
