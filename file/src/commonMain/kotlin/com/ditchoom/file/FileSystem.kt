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
        withContext(NonCancellable) { scope.close() }
    }
}

/** Opens [path] to read and write, runs [block] with the open file as its receiver and closes it, however [block] ends. */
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
        return scope.block()
    } finally {
        withContext(NonCancellable) { scope.close() }
    }
}

/** Opens [path] to append, runs [block] with the open file as its receiver and closes it, however [block] ends. */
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
        return scope.block()
    } finally {
        withContext(NonCancellable) { scope.close() }
    }
}

/**
 * The one safe way to replace a file whole (a store's record, a cache entry): [block] writes a new file beside [path], and
 * only when it answers ok is that file made [durability] durable and renamed over [path], so a reader sees the old file or the
 * new one, never half of either. When [block] fails or throws, [path] is untouched and the new file is removed. One replace
 * of a path at a time: a second meets [FileFailure.AlreadyExists] on the new file's name. An engine that can also makes the
 * directory entry durable; this one does not.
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
    val parent = path.parent
    val beside =
        (if (parent == null) FilePath.of("${path.name}$REPLACING_SUFFIX") else parent.resolve("${path.name}$REPLACING_SUFFIX"))
            .fold({ it }, { return Outcome.failed(it) })
    val opened = openedReplacement(beside, path)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as WriteScope
    var moved = false
    try {
        val made = scope.block().fold({ it }, { return Outcome.failed(it) })
        if (durability != Durability.None) {
            val synced = syncedScope(scope, durability)
            if (synced is Failure) return Outcome.failed(synced)
        }
        scope.close()
        val renamed = movedFile(beside, path)
        if (renamed is Failure) return Outcome.failed(renamed)
        moved = true
        return Outcome.ok(made)
    } finally {
        withContext(NonCancellable) {
            scope.close()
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

@PublishedApi
internal suspend fun FileSystem.openedReplacement(
    path: FilePath,
    of: FilePath,
): Any = engine.openReplacement(path, of).fold({ it }, { it })

@PublishedApi
internal suspend fun FileSystem.openedAppend(
    path: FilePath,
    create: Create,
): Any = engine.openAppend(path, create).fold({ it }, { it })

@PublishedApi
internal suspend fun syncedScope(
    scope: WriteScope,
    durability: Durability,
): Any = scope.sync(durability).fold({ Unit }, { it })

@PublishedApi
internal suspend fun FileSystem.movedFile(
    from: FilePath,
    to: FilePath,
): Any = engine.move(from, to).fold({ Unit }, { it })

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
