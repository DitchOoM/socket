@file:OptIn(InternalIoApi::class, kotlin.contracts.ExperimentalContracts::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Instant

/**
 * What a file system's engine does: the opens a scope is made from, and the calls that need no scope. The engines of this
 * library and `FakeFileSystem` implement it; a program is handed a [FileSystem] and never calls an engine.
 */
@InternalIoApi
@ExperimentalIoApi
interface FileEngine {
    /** Opens the file at [path] to read. */
    suspend fun openRead(path: FilePath): Outcome<ReadScope>

    /** Opens the file at [path] to read and to write at positions of the caller's choosing. */
    suspend fun openWrite(
        path: FilePath,
        create: Create = Create.IfMissing,
    ): Outcome<WriteScope>

    /**
     * Makes the new file [path] that [FileSystem.replace] writes beside the file [of] and renames over it, and opens it to write
     * as [openWrite] with [Create.New] does. It has the access of [of] from its creation (see [FileSystem.replace]); when nothing
     * is at [of], it is made as any new file is.
     */
    suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope>

    /** Opens the file at [path] to add to its end, atomically for each [AppendScope.append]. */
    suspend fun openAppend(
        path: FilePath,
        create: Create = Create.IfMissing,
    ): Outcome<AppendScope>

    /** What is at [path]. */
    suspend fun metadata(path: FilePath): Outcome<FileMetadata>

    /** Makes the directory at [path] and any missing ones above it; nothing to do when it exists. */
    suspend fun createDirectories(path: FilePath): Outcome<Unit>

    /** Removes the file or empty directory at [path]. */
    suspend fun delete(
        path: FilePath,
        missing: Missing = Missing.Fail,
    ): Outcome<Unit>

    /** Renames [from] to [to], replacing a file already there, atomically within one volume; [FileFailure.CrossDevice] otherwise. */
    suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit>

    /**
     * Calls [block] for each entry of the directory [dir], in no promised order, without building a list. [block] must not
     * suspend or call this file system.
     */
    suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit>

    /** Makes the entries of the directory [dir] [durability] durable, and answers the level it reached. */
    suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability>

    /** Takes the lock of [path] if nobody has it, without waiting. */
    suspend fun lock(path: FilePath): Outcome<LockAnswer>
}

/**
 * The files of one machine, behind a value a program is handed rather than reaches for: a test is given a
 * `FakeFileSystem`'s [system][com.ditchoom.io.testkit.FakeFileSystem.system] (in `io-testkit`) and runs with no disk. Every
 * call is `suspend`, answers a typed [Outcome] and never blocks the caller's thread, so it is safe from an Android main
 * thread. A call a platform cannot do answers [FileFailure.Unsupported], never an exception.
 *
 * A file is only ever used inside a block, whose receiver is the open file ([ReadScope], [WriteScope], [AppendScope]): writing
 * a scope opened to read does not compile, nothing is left to close, and a scope kept past its block answers
 * [FileFailure.Closed]. [read], [write], [append] and [replace] are the way in; a long-lived file is a block that runs long.
 * Open and body failures are one [Outcome]: a block answers an [Outcome], and so does the call.
 *
 * [FileSystem.System] is the platform's own files. Every other [FileSystem] is made by an engine (`FakeFileSystem` for tests).
 */
@ExperimentalIoApi
class FileSystem
    @InternalIoApi
    constructor(
        @property:PublishedApi internal val engine: FileEngine,
    ) {
        /** What is at [path]. */
        suspend fun metadata(path: FilePath): Outcome<FileMetadata> = engine.metadata(path)

        /** Makes the directory at [path] and any missing ones above it; nothing to do when it exists. */
        suspend fun createDirectories(path: FilePath): Outcome<Unit> = engine.createDirectories(path)

        /** Removes the file or empty directory at [path]. */
        suspend fun delete(
            path: FilePath,
            missing: Missing = Missing.Fail,
        ): Outcome<Unit> = engine.delete(path, missing)

        /** Renames [from] to [to], replacing a file already there, atomically within one volume; [FileFailure.CrossDevice] otherwise. */
        suspend fun move(
            from: FilePath,
            to: FilePath,
        ): Outcome<Unit> = engine.move(from, to)

        /**
         * Calls [block] for each entry of the directory [dir], in no promised order, without building a list. [block] must
         * not suspend or call this file system.
         */
        suspend fun listEach(
            dir: FilePath,
            block: (FilePath, FileKind) -> Unit,
        ): Outcome<Unit> = engine.listEach(dir, block)

        /**
         * Makes the entries of the directory [dir] [durability] durable: which names are in it, after a [Create], a [move] or a
         * [delete]. A file's own sync does not promise its name, so a file made and synced can be missing after a power loss until the
         * directory that holds it is synced too; a new directory needs the one above it synced. It says nothing about the
         * content of the files. It answers the level it reached, as a file's sync does. A failed sync is [FileFailure.SyncFailed]. Windows has no such call:
         * [FileFailure.Unsupported] with [FileFeature.DirectorySync].
         */
        suspend fun syncDirectory(
            dir: FilePath,
            durability: Durability,
        ): Outcome<Durability> = engine.syncDirectory(dir, durability)

        /**
         * Takes the lock of the file or directory at [path], which one owner at a time can have, whether the others are in other
         * processes or in this one; it never waits. See [FileLock] for what the lock is and what it is not. A [path] with nothing
         * at it is [FileFailure.NotFound].
         *
         * ```
         * when (val answer = fs.lock(dir).orReturn { why -> return why }) {
         *     is LockAnswer.Held -> open(answer.lock)
         *     LockAnswer.HeldByAnother -> inUse()
         *     is LockAnswer.Unsupported -> refuse(answer.why)
         * }
         * ```
         */
        suspend fun lock(path: FilePath): Outcome<LockAnswer> = engine.lock(path)

        companion object
    }

/** What an open does when nothing is at the path. */
@ExperimentalIoApi
enum class Create {
    /** Opens the file, making it empty when it is missing. */
    IfMissing,

    /** Makes the file; [FileFailure.AlreadyExists] when there is one. */
    New,

    /** Opens the file; [FileFailure.NotFound] when it is missing. */
    Existing,
}

/** What a delete does when nothing is at the path. */
@ExperimentalIoApi
enum class Missing {
    /** [FileFailure.NotFound]. */
    Fail,

    /** Nothing: the file is gone, as it was asked to be. */
    Ignore,
}

/** What a path names. */
@ExperimentalIoApi
enum class FileKind {
    File,
    Directory,

    /** A link, device or socket: something this contract does not read or write. */
    Other,
}

/** What the system knows of a path: its [size], its [kind] and when it was last [modified]. */
@ExperimentalIoApi
class FileMetadata(
    val size: ByteCount,
    val kind: FileKind,
    val modified: Instant,
) {
    override fun toString(): String = "FileMetadata(size=$size, kind=$kind, modified=$modified)"
}

/**
 * Opens [path] to read, runs [block] with the open file as its receiver and closes the file, however [block] ends. The block
 * does not run when the open fails: the answer is that failure, as it is [block]'s own failure when it fails.
 *
 * ```
 * val size = fs.read(path) { reader().read(atLeast = 4) { readInt() } }.orReturn { why -> return why }
 * ```
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.read(
    path: FilePath,
    block: ReadScope.() -> Outcome<R>,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val opened = openedRead(path)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as ReadScope
    try {
        return scope.block()
    } finally {
        withContext(NonCancellable) { scope.close().fold({ }, { }) }
    }
}

/**
 * Opens [path] to read and write, runs [block] with the open file as its receiver and closes it, however [block] ends. A failure of the
 * close is the answer when the block had none: some volumes (network ones) say only then that they could not store what was written.
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.write(
    path: FilePath,
    create: Create = Create.IfMissing,
    block: WriteScope.() -> Outcome<R>,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val opened = openedWrite(path, create)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as WriteScope
    try {
        val made = scope.block().fold({ it }, { return Outcome.failed(it) })
        val closed = closedScope(scope)
        if (closed is Failure) return Outcome.failed(closed)
        return Outcome.ok(made)
    } finally {
        withContext(NonCancellable) { scope.close().fold({ }, { }) }
    }
}

/** Opens [path] to append, runs [block] with the open file as its receiver and closes it, however [block] ends; a failure to close as in [write]. */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.append(
    path: FilePath,
    create: Create = Create.IfMissing,
    block: AppendScope.() -> Outcome<R>,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val opened = openedAppend(path, create)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as AppendScope
    try {
        val made = scope.block().fold({ it }, { return Outcome.failed(it) })
        val closed = closedScope(scope)
        if (closed is Failure) return Outcome.failed(closed)
        return Outcome.ok(made)
    } finally {
        withContext(NonCancellable) { scope.close().fold({ }, { }) }
    }
}

/**
 * The one safe way to replace a file whole (a store's record, a cache entry): [block] writes a new file beside [path], and
 * only when it answers ok is that file made [durability] durable and renamed over [path], so a reader sees the old file or the
 * new one, never half of either. When [block] fails or throws, [path] is untouched and the new file is removed. Of several
 * replaces of a path at once each writes a file of its own, and the last to finish stays. A process that dies in the middle leaves
 * its new file (`<name>.replacing`, or `<name>.replacing-1` and so on when that name is taken). Nothing removes it, since it could be
 * a running replace's: a program that knows it is the only one (it holds the [FileSystem.lock]) may.
 *
 * With a [durability] other than [Durability.None] the new file's name is made durable too, by a sync of its directory. When only that
 * fails, the new file is in place and the answer is [FileFailure.NameNotDurable].
 *
 * **[Durability.None] can lose both files.** It guards against a crash of the program and not against a power loss: a system may put the
 * new name on the drive before the new bytes, and then what is at [path] afterwards is neither the old file nor the new one, but an empty
 * or a half written one. Ask for [Durability.Ordered] or more for anything that cannot be made again.
 *
 * The new file has the owner, group and read, write and execute bits (0777; setuid, setgid and sticky are not carried to new
 * content) of the file [path] leads to, from its creation and so before [block] runs, never wider than the old file gave, and a
 * symbolic link at [path] is replaced itself while the new file takes what it led to; with no old file, or only a dangling
 * link, the new file is made as [write] makes one. When the owner cannot be kept (a process of another user that may not give
 * files away) the call fails with [FileFailure.AccessDenied] and [path] is as it was, so another user never owns the new content
 * unnoticed; when only the group cannot be kept the group's bits are left out and the others' bits are what the old file gave.
 * A change is asked of the system only where the new file differs from the old one, and a volume that keeps no owners or bits (vfat,
 * SMB, shared storage) is no failure: when the system refuses or ignores it, the replace goes on as long as the new file is no
 * wider than the old one was.
 * The JVM on Windows has no permission bits to read, so there the new file gets the access list its directory gives a new
 * file, and the old file's list is not kept by the rename.
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.replace(
    path: FilePath,
    durability: Durability,
    block: WriteScope.() -> Outcome<R>,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val opened = openedBeside(path)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as WriteScope
    val beside = scope.path
    var moved = false
    try {
        val made = scope.block().fold({ it }, { return Outcome.failed(it) })
        if (durability != Durability.None) {
            val synced = syncedScope(scope, durability)
            if (synced is Failure) return Outcome.failed(synced)
        }
        val closed = closedScope(scope)
        if (closed is Failure) return Outcome.failed(closed)
        val renamed = movedFile(beside, path)
        if (renamed is Failure) return Outcome.failed(renamed)
        moved = true
        if (durability != Durability.None) {
            val named = syncedName(path, durability)
            if (named is Failure) return Outcome.failed(named)
        }
        return Outcome.ok(made)
    } finally {
        withContext(NonCancellable) {
            scope.close().fold({ }, { })
            if (!moved) engine.delete(beside, Missing.Ignore).fold({ }, { })
        }
    }
}

/*
 * The suspending steps of the inline functions above answer `Any` (the scope, or the Failure), never a value-class Outcome that
 * the inline body folds with a non-local return: Kotlin (2.4.21 and 2.5.0 alike) mis-compiles that when the inline function is
 * inlined into another module and the call really suspends, reading the resumed answer back as an Outcome inside an Outcome.
 */
@PublishedApi
internal suspend fun FileSystem.openedRead(path: FilePath): Any = engine.openRead(path).fold({ it }, { it })

@PublishedApi
internal suspend fun FileSystem.openedWrite(
    path: FilePath,
    create: Create,
): Any = engine.openWrite(path, create).fold({ it }, { it })

/** Makes a file beside [path], with the access of the file [path] leads to, under the first name of a replace's that is free. */
@PublishedApi
internal suspend fun FileSystem.openedBeside(path: FilePath): Any {
    var taken = 0
    while (true) {
        val beside = nameBeside(path, taken)
        if (beside !is FilePath) return beside
        // Not cancelled in between: only who has the open file removes it again.
        val opened = withContext(NonCancellable) { engine.openReplacement(beside, path).fold({ it }, { it }) }
        if (opened !is FileFailure.AlreadyExists) return opened
        taken++
    }
}

/** The name a replace of [path] gives its new file when [taken] names before it are taken, or the failure that says it is no path. */
private fun nameBeside(
    path: FilePath,
    taken: Int,
): Any {
    val suffix = REPLACING_SUFFIX + if (taken == 0) "" else "-$taken"
    val name = path.name.startWithin(LONGEST_NAME - suffix.length) + suffix
    val parent = path.parent
    return (if (parent == null) FilePath.of(name) else parent.resolve(name)).fold({ it }, { it })
}

@PublishedApi
internal suspend fun FileSystem.openedAppend(
    path: FilePath,
    create: Create,
): Any = engine.openAppend(path, create).fold({ it }, { it })

@PublishedApi
internal suspend fun syncedScope(
    scope: WriteScope,
    durability: Durability,
): Any = scope.sync(durability).atLeast(durability).fold({ Unit }, { it })

/** Makes the name [path] [durability] durable: [Unit], or the [FileFailure.NameNotDurable]. */
@PublishedApi
internal suspend fun FileSystem.syncedName(
    path: FilePath,
    durability: Durability,
): Any {
    val dir = path.parent ?: FilePath.Here
    return engine.syncDirectory(dir, durability).atLeast(durability).fold({ Unit }, { FileFailure.NameNotDurable(path, it) })
}

/** Closes [scope]: [Unit], or the [Failure] the system told, which can be the first word of bytes it could not store. */
@PublishedApi
internal suspend fun closedScope(scope: WriteScope): Any = closed { scope.close() }

/** As the [closedScope] of a [WriteScope]. */
@PublishedApi
internal suspend fun closedScope(scope: AppendScope): Any = closed { scope.close() }

private suspend fun closed(close: suspend () -> Outcome<Unit>): Any = withContext(NonCancellable) { close().fold({ Unit }, { it }) }

/** The rename of a replace, whose caller must know whether it happened: the name it frees may be another replace's the moment after. */
@PublishedApi
internal suspend fun FileSystem.movedFile(
    from: FilePath,
    to: FilePath,
): Any = withContext(NonCancellable) { engine.move(from, to).fold({ Unit }, { it }) }

/** As much of this name, from its start, as [bytes] of UTF-8 hold. */
private fun String.startWithin(bytes: Int): String {
    var end = 0
    var used = 0
    while (end < length) {
        val isPair = this[end].isHighSurrogate()
        used +=
            when {
                isPair -> 4
                this[end].code < 0x80 -> 1
                this[end].code < 0x800 -> 2
                else -> 3
            }
        if (used > bytes) break
        end += if (isPair) 2 else 1
    }
    return substring(0, end)
}

/** The bytes a name may have on every common file system. */
private const val LONGEST_NAME = 255

/** The suffix of the file a [replace] writes beside its target. */
@PublishedApi
internal const val REPLACING_SUFFIX: String = ".replacing"

/** What an engine finds at the file a replace replaces: nothing to copy from, or the [Kept] access (its bits, owner and group). */
internal sealed interface OldFile<out P> {
    /** No file, or no plain file: the new file is made as an ordinary one, and the move over it works or fails as it did. */
    data object Absent : OldFile<Nothing>

    class Kept<out P>(
        val permissions: P,
    ) : OldFile<P>
}
