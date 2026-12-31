package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap

/**
 * The locks of the JVM and Android engine: `FileChannel.tryLock`, which is POSIX `fcntl(F_SETLK)` on Unix and `LockFileEx` on Windows.
 *
 * A POSIX lock belongs to the process and ends when the process closes *any* descriptor of the file, so this class never opens a
 * lock file that this process already holds: [slots] knows those by the file's identity (device and inode), read without opening
 * it. [lane] runs one call at a time, because making a missing lock file opens and closes it, and must not do so
 * under a call that just locked it.
 */
internal class JvmLocks(
    private val lane: FileLane,
    /** What a file is, whatever name it was reached by. */
    private val identity: (Path) -> Any = ::identityOf,
) {
    private sealed interface Slot {
        /** Held through this engine. Keeping [lock], and with it its channel, is what keeps a lock whose [FileLock] was dropped. */
        class Held(
            val lock: java.nio.channels.FileLock,
        ) : Slot

        /**
         * Another copy of this code in the same JVM (a second class loader), or the program itself, holds the lock: closing [channel]
         * would end it, so it stays open and the next try uses it again.
         */
        class Parked(
            val channel: FileChannel,
        ) : Slot
    }

    suspend fun lock(path: FilePath): Outcome<FileLock, Failure> =
        lane.make({ it.release() }) {
            guard(path) {
                val real = Paths.get(path.text).toRealPath()
                val kind = if (Files.isDirectory(real)) FileKind.Directory else FileKind.File
                val file = lockFileOf(real.toString(), kind).fold({ Paths.get(it.text) }, { return@guard Outcome.failed(it) })
                while (true) {
                    val answer = attempt(path, file)
                    if (answer is Attempt.Done) return@guard answer.outcome
                }
                @Suppress("UNREACHABLE_CODE")
                Outcome.failed(FileFailure.Locked(path))
            }
        }

    private sealed interface Attempt {
        class Done(
            val outcome: Outcome<FileLock, Failure>,
        ) : Attempt

        /** Somebody deleted the lock file while it was being locked: the lock is on a file no one else will find. */
        object FileWentAway : Attempt
    }

    private fun attempt(
        path: FilePath,
        file: Path,
    ): Attempt {
        create(file)
        val key =
            try {
                identity(file)
            } catch (_: NoSuchFileException) {
                return Attempt.FileWentAway
            }
        val channel =
            when (val slot = slots[key]) {
                is Slot.Held -> return Attempt.Done(Outcome.failed(FileFailure.Locked(path)))
                is Slot.Parked -> slot.channel
                null ->
                    try {
                        FileChannel.open(file, StandardOpenOption.WRITE)
                    } catch (_: NoSuchFileException) {
                        return Attempt.FileWentAway
                    }
            }
        val lock =
            try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                slots[key] = Slot.Parked(channel)
                return Attempt.Done(Outcome.failed(FileFailure.Locked(path)))
            } catch (e: IOException) {
                drop(key, channel)
                return Attempt.Done(if (e.saysNoLocks()) Outcome.failed(FileFailure.Unsupported(FileFeature.VolumeLocks)) else throw e)
            }
        if (lock == null) {
            // Another process has it, so nothing in this one does, and closing the file ends no lock.
            drop(key, channel)
            return Attempt.Done(Outcome.failed(FileFailure.Locked(path)))
        }
        val now =
            try {
                identity(file)
            } catch (_: NoSuchFileException) {
                null
            } catch (e: Throwable) {
                // Nobody could find this lock again, to be told of it or to end it.
                drop(key, channel)
                throw e
            }
        if (now != key) {
            drop(key, channel)
            return Attempt.FileWentAway
        }
        slots[key] = Slot.Held(lock)
        return Attempt.Done(Outcome.ok(FileLock(path) { lane.always { Outcome.ok(drop(key, channel)) }.fold({ }, { }) }))
    }

    /** Closes [channel], which ends its lock, and then forgets it: in between, a caller here is told that the lock is held. */
    private fun drop(
        key: Any,
        channel: FileChannel,
    ) {
        try {
            channel.close()
        } catch (_: IOException) {
            // The descriptor is released either way.
        }
        slots.remove(key)
    }

    /** Makes the lock file, readable by its owner only, unless there is one. */
    private fun create(file: Path) {
        try {
            if (file.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            } else {
                Files.createFile(file)
            }
        } catch (_: FileAlreadyExistsException) {
            // Made by an earlier owner: a lock file is never deleted.
        }
    }

    /** `ENOLCK`, `ENOTSUP` and `EOPNOTSUPP`, as `strerror` words them: the JDK gives no number. */
    private fun IOException.saysNoLocks(): Boolean {
        val said = message.orEmpty()
        return said.contains("No locks available", ignoreCase = true) || said.contains("not supported", ignoreCase = true)
    }

    private companion object {
        /** Every lock file this process has open: a POSIX lock is the process's, so its record is too. */
        val slots = ConcurrentHashMap<Any, Slot>()
    }
}

/** What [file] is, whatever name it was reached by: device and inode, or the resolved path on Windows, which gives no such key. */
internal fun identityOf(file: Path): Any =
    Files.readAttributes(file, BasicFileAttributes::class.java).fileKey() ?: file.toRealPath().toString()
