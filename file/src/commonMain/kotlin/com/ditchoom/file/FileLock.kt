package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference

/** What [FileSystem.lock] found. */
@ExperimentalIoApi
sealed interface LockAnswer {
    /** The lock is this caller's until it releases [lock] or the process ends. */
    @Value
    class Held(
        val lock: FileLock,
    ) : LockAnswer {
        override fun toString(): String = "LockAnswer.Held($lock)"
    }

    /** Somebody has it: another process, or this one through an earlier [FileSystem.lock]. */
    data object HeldByAnother : LockAnswer {
        override fun toString(): String = "LockAnswer.HeldByAnother"
    }

    /** No lock can be had here, for [why]; whether somebody uses the path is not known. */
    @Value
    class Unsupported(
        val why: LockProblem,
    ) : LockAnswer {
        override fun toString(): String = "LockAnswer.Unsupported(why=$why)"
    }
}

/** Why there is no lock to be had. */
@ExperimentalIoApi
enum class LockProblem {
    /** The volume keeps no locks, or (Node on Linux) is not one of the local file systems on which an owner's death can be proven. */
    Volume,

    /** The platform gives this engine no lock: Node on anything but Linux and macOS. */
    Platform,
}

/**
 * The lock of the file or directory at [path], held. It keeps out those who ask for the same lock through [FileSystem.lock], in any
 * process of this machine and in this one; it stops nobody from reading, writing or deleting the files without asking.
 *
 * **Where it is.** On an empty file of its own: `.lock` inside a directory, `<name>.lock` beside a file (a symbolic link is
 * followed first; two hard links to one file are two locks). It is never on the data, because POSIX drops a process's lock when *any*
 * descriptor of the locked file is closed, so reading a locked file once would unlock it. For the same reason nothing else in
 * the process may open the lock file: on the JVM and Android that ends the lock. The file stays after [release]; leave it.
 *
 * **How it ends.** By [release], or by the system when the process dies, however it dies. A [FileLock] that is dropped without
 * [release] is still held, until the process ends: no finalizer releases it, so a lock never ends because a collector ran.
 *
 * **What nobody tells its holder.** The systems have no signal for a lock that is gone, and this class cannot tell either: if
 * somebody deletes the lock file, the next one to ask makes a new file and gets a lock too; if a network volume loses its server and
 * drops the lock, the holder goes on unaware. Keep locked data in a directory only the application touches, on a local
 * volume. Whoever deletes a locked directory does it while holding its lock.
 *
 * **Which engines keep each other out.** On a Mac all of them. On Linux and Android the JVM and native ones; Node on Linux has no
 * system lock and keeps out only other Node processes: it holds a Unix socket in `<lock file>.node/`, whose refusal of a
 * connection is the kernel's word that its owner is dead. That works across containers that share the directory, not across machines,
 * so on a network volume it answers [LockProblem.Volume].
 *
 * On iOS a lock held in an app group container while the app is suspended gets the app killed by the system: release it before, or
 * keep the data in the app's own container.
 */
@ExperimentalIoApi
class FileLock
    @InternalIoApi
    constructor(
        /** What was locked, as it was asked for. */
        val path: FilePath,
        letGo: suspend () -> Unit,
    ) {
        private val onRelease = AtomicReference(letGo)

        /** Gives the lock up, a cancelled caller's too. Only the first call does anything. */
        suspend fun release() {
            val letGo = onRelease.exchange(RELEASED)
            withContext(NonCancellable) { letGo() }
        }

        override fun toString(): String = "FileLock(path=$path)"
    }

private val RELEASED: suspend () -> Unit = {}

/** Gives up the lock [answer] holds, if it holds one. */
internal suspend fun letGo(answer: LockAnswer) {
    if (answer is LockAnswer.Held) answer.lock.release()
}

/** The name of a lock file inside a directory, and what is added to a file's name for the one beside it. */
internal const val LOCK_SUFFIX: String = ".lock"

/** The lock file of what is at [real], an existing path with its links resolved. */
internal fun lockFileOf(
    real: String,
    kind: FileKind,
): Outcome<FilePath> = FilePath.of(if (kind == FileKind.Directory) "${real.trimEnd('/')}/$LOCK_SUFFIX" else real + LOCK_SUFFIX)
