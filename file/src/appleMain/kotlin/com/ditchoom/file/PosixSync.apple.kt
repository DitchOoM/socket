@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EINVAL
import platform.posix.ENODEV
import platform.posix.ENOTSUP
import platform.posix.ENOTTY
import platform.posix.EOPNOTSUPP
import platform.posix.F_FULLFSYNC
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.fsync
import platform.posix.stat
import kotlin.time.Instant

/**
 * `fsync` does not flush the drive's cache on Apple, so the two levels are the two `fcntl`s that do (`sys/fcntl.h`). A volume that
 * has no barrier gets the full flush, which is more. One that has neither (a network volume) gets a plain `fsync`, as from the JDK,
 * SQLite and libuv, and the answer says that this reached neither level. Only a volume that does not know the command: a sync that was
 * tried and failed is never tried again in a weaker way, which could succeed though bytes were lost.
 */
internal actual fun syncDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure> {
    if (durability == Durability.InSystem) return Outcome.ok(durability)
    if (durability == Durability.Ordered) {
        val barrier = untilUninterrupted { fcntl(fd, F_BARRIERFSYNC) }
        if (barrier == 0) return Outcome.ok(Durability.Ordered)
        if (!isUnknownCommand(barrier)) return Outcome.failed(failureOf(barrier, path))
    }
    val full = untilUninterrupted { fcntl(fd, F_FULLFSYNC) }
    if (full == 0) return Outcome.ok(Durability.OnDisk)
    if (!isUnknownCommand(full)) return Outcome.failed(failureOf(full, path))
    val plain = untilUninterrupted { fsync(fd) }
    return if (plain == 0) Outcome.ok(Durability.InSystem) else Outcome.failed(failureOf(plain, path))
}

/** Whether [error] says that the volume has no such command, rather than that it failed. */
private fun isUnknownCommand(error: Int): Boolean =
    error == ENOTSUP || error == EOPNOTSUPP || error == ENOTTY || error == EINVAL || error == ENODEV

/** The same calls: Apple's file systems take them on a directory. */
internal actual fun syncDirectoryDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure> = syncDescriptor(fd, durability, path)

/** `flock`: the lock is the open file's. The kernel keeps it, the JDK's `fcntl` locks and Node's `O_EXLOCK` out of each other's way. */
internal actual fun lockDescriptor(fd: Int): Int = flock(fd, LOCK_EX or LOCK_NB)

/** `F_BARRIERFSYNC` from `sys/fcntl.h`: writes before it reach the drive before any written after it. */
private const val F_BARRIERFSYNC = 85

internal actual fun modified(st: stat): Instant = Instant.fromEpochSeconds(st.st_mtimespec.tv_sec, st.st_mtimespec.tv_nsec)
