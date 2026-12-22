@file:OptIn(InternalIoApi::class, kotlin.contracts.ExperimentalContracts::class)

package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/** Why there is no lock to be had. */
@ExperimentalIoApi
enum class LockProblem {
    /** The volume keeps no locks, or (Node on Linux) is not one of the local file systems on which an owner's death can be proven. */
    Volume,

    /** The platform gives this engine no lock: Node on anything but Linux and macOS. */
    Platform,
}

/** A lock an engine took, until [release]: what [lock] holds while its block runs. A program never has one, so none can be used after it ended. */
@InternalIoApi
@ExperimentalIoApi
class FileLock(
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

/**
 * Runs [block] while this caller has the lock of the file or directory at [path], which one owner at a time can have, whether the others are in
 * other processes or in this one, and gives the lock up however [block] ends. A program that keeps a directory to itself runs inside the block.
 *
 * ```
 * fs.lock(dir) { serve(dir) }.orReturn { why -> return if (why is FileFailure.Locked) inUse() else failed(why) }
 * ```
 *
 * It never waits: when another has the lock the block does not run, and the answer is [FileFailure.Locked]. Where no lock can be had it is
 * [FileFailure.NoLocks], and whether somebody uses the path is not known. A [path] with nothing at it is [FileFailure.NotFound].
 *
 * The lock keeps out those who ask for the same lock through this function, in any process of this machine and in this one; it stops nobody from
 * reading, writing or deleting the files without asking.
 *
 * **Where it is.** On an empty file of its own: `.lock` inside a directory, `<name>.lock` beside a file (a symbolic link is
 * followed first; two hard links to one file are two locks). It is never on the data, because POSIX drops a process's lock when *any*
 * descriptor of the locked file is closed, so reading a locked file once would unlock it. For the same reason nothing else in
 * the process may open the lock file: on the JVM and Android that ends the lock. The file stays afterwards; leave it.
 *
 * **How it ends.** With the block, or by the system when the process dies, however it dies.
 *
 * **What nobody tells its holder.** The systems have no signal for a lock that is gone, and this function cannot tell either: if
 * somebody deletes the lock file, the next one to ask makes a new file and gets a lock too; if a network volume loses its server and
 * drops the lock, the holder goes on unaware. Keep locked data in a directory only the application touches, on a local
 * volume. Whoever deletes a locked directory does it while holding its lock.
 *
 * **Which engines keep each other out.** On a Mac all of them. On Linux and Android the JVM and native ones; Node on Linux has no
 * system lock and keeps out only other Node processes: it holds a Unix socket in `<lock file>.node/`, whose refusal of a
 * connection is the kernel's word that its owner is dead. That works across containers that share the directory, not across machines,
 * so on a network volume it answers [LockProblem.Volume].
 *
 * On iOS a lock held in an app group container while the app is suspended gets the app killed by the system: end the block before, or
 * keep the data in the app's own container.
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.lock(
    path: FilePath,
    block: () -> Outcome<R>,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val taken = takenLock(path)
    if (taken is Failure) return Outcome.failed(taken)
    val lock = taken as FileLock
    try {
        return block()
    } finally {
        lock.release()
    }
}

/** The [FileLock] of [path], or the [Failure] (as [openedRead], for the same reason). */
@PublishedApi
internal suspend fun FileSystem.takenLock(path: FilePath): Any = engine.lock(path).fold({ it }, { it })

/** The name of a lock file inside a directory, and what is added to a file's name for the one beside it. */
internal const val LOCK_SUFFIX: String = ".lock"

/** The lock file of what is at [real], an existing path with its links resolved. */
internal fun lockFileOf(
    real: String,
    kind: FileKind,
): Outcome<FilePath> = FilePath.of(if (kind == FileKind.Directory) "${real.trimEnd('/')}/$LOCK_SUFFIX" else real + LOCK_SUFFIX)
