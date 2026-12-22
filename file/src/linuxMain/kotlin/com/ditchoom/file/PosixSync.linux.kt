@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.fdatasync
import platform.posix.fsync
import platform.posix.stat

internal actual fun syncDescriptor(
    fd: Int,
    durability: Durability,
): Int =
    when (durability) {
        Durability.None -> 0
        Durability.Ordered -> fdatasync(fd)
        Durability.Flushed -> fsync(fd)
    }

internal actual fun modifiedSeconds(st: stat): Long = st.st_mtim.tv_sec
