@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.EACCES
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.ENOLCK
import platform.posix.ENOSYS
import platform.posix.ENOTSUP
import platform.posix.EOPNOTSUPP
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.errno
import platform.posix.free
import platform.posix.fstat
import platform.posix.open
import platform.posix.realpath
import platform.posix.stat

/**
 * Takes the lock of [path] on its lock file: a lock that belongs to the open file, not to the process, so a second try in this process
 * meets it like any other and closing another descriptor of the file does not end it ([lockDescriptor]).
 */
internal fun posixLock(
    path: FilePath,
    lane: FileLane,
): Outcome<FileLock, Failure> {
    val resolved = realpath(path.text, null) ?: return Outcome.failed(failureOf(errno, path))
    val real = resolved.toKString()
    free(resolved)
    val file = lockFileOf(real, kindOfPath(real)).fold({ it.text }, { return Outcome.failed(it) })
    while (true) {
        val fd = open(file, O_RDWR or O_CREAT or O_CLOEXEC, OWNER_ONLY)
        if (fd < 0) {
            val e = errno
            if (e == EINTR) continue
            return Outcome.failed(failureOf(e, path))
        }
        val failed = untilUninterrupted { lockDescriptor(fd) }
        if (failed == 0 && isStill(fd, file)) {
            return Outcome.ok(FileLock(path) { lane.always { Outcome.ok(close(fd)) }.fold({ }, { }) })
        }
        close(fd)
        // Locked, but somebody deleted the file meanwhile: this lock is on a file no one else will find, so make a new one.
        if (failed == 0) continue
        return when (failed) {
            EAGAIN, EACCES -> Outcome.failed(FileFailure.Locked(path))
            ENOLCK, ENOTSUP, EOPNOTSUPP, EINVAL, ENOSYS -> Outcome.failed(FileFailure.Unsupported(FileFeature.VolumeLocks))
            else -> Outcome.failed(failureOf(failed, path))
        }
    }
}

/** Whether [file] still names what [fd] has open. */
private fun isStill(
    fd: Int,
    file: String,
): Boolean =
    memScoped {
        val open = alloc<stat>()
        val named = alloc<stat>()
        fstat(fd, open.ptr) == 0 && stat(file, named.ptr) == 0 && open.st_ino == named.st_ino && open.st_dev == named.st_dev
    }

/** `rw-------`. */
private const val OWNER_ONLY = 384
