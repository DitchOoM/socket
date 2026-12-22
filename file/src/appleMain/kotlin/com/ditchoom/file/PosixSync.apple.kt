@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_FULLFSYNC
import platform.posix.fcntl
import platform.posix.stat

/** `fsync` does not flush the drive's cache on Apple, so the two levels are the two `fcntl`s that do (`sys/fcntl.h`). */
internal actual fun syncDescriptor(
    fd: Int,
    durability: Durability,
): Int =
    when (durability) {
        Durability.None -> 0
        Durability.Ordered -> fcntl(fd, F_BARRIERFSYNC)
        Durability.Flushed -> fcntl(fd, F_FULLFSYNC)
    }

/** `F_BARRIERFSYNC` from `sys/fcntl.h`: writes before it reach the drive before any written after it. */
private const val F_BARRIERFSYNC = 85

internal actual fun modifiedSeconds(st: stat): Long = st.st_mtimespec.tv_sec
