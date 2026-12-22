@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EINVAL
import platform.posix.ENOTSUP
import platform.posix.ENOTTY
import platform.posix.F_FULLFSYNC
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.stat

/**
 * `fsync` does not flush the drive's cache on Apple, so the two levels are the two `fcntl`s that do (`sys/fcntl.h`). A volume that
 * has no barrier gets the full flush, which is more; one that has neither (a network volume) fails the call.
 */
internal actual fun syncDescriptor(
    fd: Int,
    durability: Durability,
): Int =
    when (durability) {
        Durability.None -> 0
        Durability.Ordered -> {
            val rc = fcntl(fd, F_BARRIERFSYNC)
            if (rc < 0 && errno.let { it == ENOTSUP || it == ENOTTY || it == EINVAL }) fcntl(fd, F_FULLFSYNC) else rc
        }
        Durability.Flushed -> fcntl(fd, F_FULLFSYNC)
    }

/** The same two calls: Apple's file systems take them on a directory. */
internal actual fun syncDirectoryDescriptor(
    fd: Int,
    durability: Durability,
): Int = syncDescriptor(fd, durability)

/** `flock`: the lock is the open file's. The kernel keeps it, the JDK's `fcntl` locks and Node's `O_EXLOCK` out of each other's way. */
internal actual fun lockDescriptor(fd: Int): Int = flock(fd, LOCK_EX or LOCK_NB)

/** `F_BARRIERFSYNC` from `sys/fcntl.h`: writes before it reach the drive before any written after it. */
private const val F_BARRIERFSYNC = 85

internal actual fun modifiedSeconds(st: stat): Long = st.st_mtimespec.tv_sec
