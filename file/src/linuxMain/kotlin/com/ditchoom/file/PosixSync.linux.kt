@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.F_WRLCK
import platform.posix.SEEK_SET
import platform.posix.fcntl
import platform.posix.fdatasync
import platform.posix.flock
import platform.posix.fsync
import platform.posix.stat
import kotlin.time.Instant

/** Both calls wait for the drive, so whichever was asked for, the bytes are [Durability.OnDisk]. */
internal actual fun syncDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure> =
    when (durability) {
        Durability.InSystem -> Outcome.ok(durability)
        Durability.Ordered -> flushed(path) { fdatasync(fd) }
        Durability.OnDisk -> flushed(path) { fsync(fd) }
    }

/** `fsync` for both: `fdatasync` may leave out metadata it thinks a reader of data does not need, and a directory is metadata. */
internal actual fun syncDirectoryDescriptor(
    fd: Int,
    durability: Durability,
    path: FilePath,
): Outcome<Durability, Failure> = syncDescriptor(fd, if (durability == Durability.InSystem) durability else Durability.OnDisk, path)

private inline fun flushed(
    path: FilePath,
    call: () -> Int,
): Outcome<Durability, Failure> {
    val failed = untilUninterrupted(call)
    return if (failed == 0) Outcome.ok(Durability.OnDisk) else Outcome.failed(failureOf(failed, path))
}

/**
 * An open file description lock (`fcntl_locking(2)`, Linux 3.15): the lock is the open file's, as `flock`'s is, and unlike `flock`'s it
 * and the POSIX locks the JDK takes keep each other out.
 */
internal actual fun lockDescriptor(fd: Int): Int =
    memScoped {
        val whole = alloc<flock>()
        whole.l_type = F_WRLCK.convert()
        whole.l_whence = SEEK_SET.convert()
        whole.l_start = 0
        whole.l_len = 0
        whole.l_pid = 0
        fcntl(fd, F_OFD_SETLK, whole.ptr)
    }

/** `F_OFD_SETLK` from `asm-generic/fcntl.h`. */
private const val F_OFD_SETLK = 37

internal actual fun modified(st: stat): Instant = Instant.fromEpochSeconds(st.st_mtim.tv_sec, st.st_mtim.tv_nsec)
