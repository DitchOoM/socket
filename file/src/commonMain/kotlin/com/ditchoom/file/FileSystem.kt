@file:OptIn(InternalIoApi::class, kotlin.contracts.ExperimentalContracts::class)
@file:MustUseReturnValues

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.path.FilePathParent
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.forManyThreads
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened>

    /** Opens the file at [path] to read and to write at positions of the caller's choosing. */
    suspend fun openWrite(
        path: FilePath,
        create: Create = Create.IfMissing,
    ): Outcome<WriteScope, FileNotOpened>

    /**
     * Makes the new file [path] that [FileSystem.replace] writes beside the file [of] and renames over it, and opens it to write
     * as [openWrite] with [Create.New] does. It has the access of [of] from its creation (see [FileSystem.replace]); when nothing
     * is at [of], it is made as any new file is.
     */
    suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, FileNotOpened>

    /** Opens the file at [path] to add to its end, atomically for each [AppendScope.append]. */
    suspend fun openAppend(
        path: FilePath,
        create: Create = Create.IfMissing,
    ): Outcome<AppendScope, FileNotOpened>

    /** What is at [path]. */
    suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead>

    /** Makes the directory at [path] and any missing ones above it; nothing to do when it exists. */
    suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged>

    /** Removes the file or empty directory at [path]. */
    suspend fun delete(
        path: FilePath,
        missing: Missing = Missing.Fail,
    ): Outcome<Unit, PathNotChanged>

    /** Renames [from] to [to], replacing a file already there, atomically within one volume; [FileFailure.CrossDevice] otherwise. */
    suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged>

    /**
     * The rename that ends a [FileSystem.replace], in the place the replace paid for when it made the new file: a lane that is full
     * (other callers' calls queued) does not refuse it, which would fail a replace that did everything but the last step. Where
     * there is no lane it is [move].
     */
    suspend fun moveReplacement(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> = move(from, to)

    /**
     * Removes the new file [path] of a replace that failed, which must not be refused for the reason the replace failed (a lane that
     * is full): nothing there is not a failure. Where there is no lane it is [delete].
     */
    suspend fun discardReplacement(path: FilePath): Outcome<Unit, PathNotChanged> = delete(path, Missing.Ignore)

    /**
     * Calls [block] for each entry of the directory [dir], in no promised order, without building a list. [block] must not
     * suspend or call this file system.
     */
    suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, PathNotRead>

    /** Makes the entries of the directory [dir] [durability] durable, and answers the level it reached, which [FileSystem] holds against [durability]. */
    suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, DirectoryNotSynced>

    /** Takes the lock of [path] if nobody has it, without waiting: [FileFailure.Locked] when somebody does, [FileFailure.Unsupported] where there are none. */
    suspend fun lock(path: FilePath): Outcome<FileLock, FileNotOpened>

    /** The same files (and the same threads and locks), with the memory of [factory]. */
    fun withBufferFactory(factory: BufferFactory): FileEngine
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
        suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead> = engine.metadata(path)

        /** Makes the directory at [path] and any missing ones above it; nothing to do when it exists. */
        suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged> = engine.createDirectories(path)

        /** Removes the file or empty directory at [path]. */
        suspend fun delete(
            path: FilePath,
            missing: Missing = Missing.Fail,
        ): Outcome<Unit, PathNotChanged> = engine.delete(path, missing)

        /**
         * Renames [from] to [to], atomically within one volume; [FileFailure.CrossDevice] otherwise. A file already at [to] is replaced by a
         * file, never by a directory: that is [FileFailure.WrongKind], and [FileFailure.NotEmpty] is a directory there with entries in it.
         *
         * **Node.js on Windows** has no rename that leaves a file alone when a directory is moved onto it. There this looks at [to] first and
         * refuses, and a file that another program makes at [to] between that look and the rename is lost. Every other platform, the JVM on
         * Windows included (JDK 17 and later), refuses in the rename itself.
         */
        suspend fun move(
            from: FilePath,
            to: FilePath,
        ): Outcome<Unit, PathNotChanged> = engine.move(from, to)

        /**
         * Calls [block] for each entry of the directory [dir], in no promised order, without building a list. [block] must
         * not suspend or call this file system.
         */
        suspend fun listEach(
            dir: FilePath,
            block: (FilePath, FileKind) -> Unit,
        ): Outcome<Unit, PathNotRead> = engine.listEach(dir, block)

        /**
         * Makes the entries of the directory [dir] [durability] durable: which names are in it, after a [Create], a [move] or a
         * [delete]. A file's own sync does not promise its name, so a file made and synced can be missing after a power loss until the
         * directory that holds it is synced too; a new directory needs the one above it synced. It says nothing about the
         * content of the files. It answers the level it reached or fails with [FileFailure.NotDurable], as a file's sync does. A failed sync is
         * [FileFailure.SyncFailed]. Windows has no such call:
         * [FileFailure.Unsupported] with [FileFeature.DirectorySync].
         */
        suspend fun syncDirectory(
            dir: FilePath,
            durability: Durability,
        ): Outcome<Durability, DirectoryNotSynced> = engine.syncDirectory(dir, durability).atLeast(durability).asDirectoryNotSynced()

        /**
         * The same files, with the memory of [factory] for what this library reads and copies: the chunks of [reader] and of a lent [read], and
         * the copy of a buffer the system cannot be given. The default is [BufferPool.io].
         */
        fun withBufferFactory(factory: BufferFactory): FileSystem = FileSystem(engine.withBufferFactory(factory.forManyThreads()))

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
 * ```kotlin given="fs: FileSystem, path: FilePath"
 * val size = fs.read(path) { reader().read(atLeast = 4) { readInt() } }.orReturn { return Outcome.failed(it) }
 * ```
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.read(
    path: FilePath,
    block: ReadScope.() -> Outcome<R, Failure>,
): Outcome<R, Failure> {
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
    block: WriteScope.() -> Outcome<R, Failure>,
): Outcome<R, Failure> {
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
    block: AppendScope.() -> Outcome<R, Failure>,
): Outcome<R, Failure> {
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
 * a running replace's: a program that knows it is the only one (it runs inside [lock]) may.
 *
 * With a [durability] other than [Durability.InSystem] the new file's name is made durable too, by a sync of its directory. When only that
 * fails, the new file is in place and the answer is [FileFailure.NameNotDurable].
 *
 * **[Durability.InSystem] can lose both files.** It guards against a crash of the program and not against a power loss: a system may put the
 * new name on the drive before the new bytes, and then what is at [path] afterwards is neither the old file nor the new one, but an empty
 * or a half written one. Ask for [Durability.Ordered] or more for anything that cannot be made again.
 *
 * **Cancellation.** A caller cancelled before the rename is asked for keeps the old file and the new file is removed; once the rename is
 * asked for it is done whatever happens to the caller (the answer is then the cancellation, and [path] holds the new file). The last
 * step that can be asked for after a cancellation is the sync of the directory, which a cancelled caller does not wait for.
 *
 * **When the replace fails**, [path] is as it was and the new file is removed with a call that a full file lane does not refuse. A new
 * file that still cannot be removed is told: [FileFailure.NewFileLeftBehind] holds its name, the failure of the replace and the failure
 * of the removal. (When the block throws, or the caller is cancelled, the removal's own failure has no answer to go in.) A name of the
 * longest size that ends in `.replacing` gets a new file a byte shorter, never the path itself.
 *
 * The new file has the owner, group and read, write and execute bits (0777; setuid, setgid and sticky are not carried to new
 * content) of the file [path] leads to, from its creation and so before [block] runs, never wider than the old file gave, and a
 * symbolic link at [path] is replaced itself while the new file takes what it led to; with no old file, or only a dangling
 * link, the new file is made as [write] makes one. It is made with the owner's bits alone, and the owner, the group and then the other
 * bits are set, so it is never wider than the old file at any moment. When the owner cannot be kept (a process of another user that may
 * not give files away) the call fails with [FileFailure.AccessDenied] and [path] is as it was, so another user never owns the new
 * content unnoticed. When only the group cannot be kept its bits are left out and the others' bits are cut to what the old group had
 * (a file of 0604 gets 0600), so people the old file shut out do not get in through the others' bits.
 *
 * **Access lists.** What the nine bits do not say is kept or the replace is refused, never dropped, wherever this process can ask for it. It
 * can on Linux and macOS natively, on the JVM from JDK 21 (foreign calls) and on Android 8 and later (`android.system.Os`): the POSIX access
 * ACL on Linux (whose mask is what the group bits then show) and the extended ACL on macOS are read from the old file and copied to the new
 * one before [block] runs, and [FileFailure.AccessDenied] says that the list could not be read or set, or that the group could not be kept
 * (the list holds the group's entry). **It cannot on JDK 17 to 20 and on Node.js**, which have no call for it: there a list on the old file is
 * neither noticed nor copied, only the nine bits are, and the new file is open to whom they open it. Where the JVM's file system has an
 * access list and no POSIX bits (Windows) the list is copied (a list that cannot be read or set is [FileFailure.AccessDenied]).
 * A change is asked of the system only where the new file differs from the old one, and a volume that keeps no owners or bits (vfat,
 * SMB, shared storage) is no failure: when the system refuses or ignores it, the replace goes on as long as the new file is no
 * wider than the old one was.
 * On the JVM the changes are made by name (the JDK has no call on an open channel), with links not followed and the file at the name
 * compared by its file key with the file that was created; a regular file swapped in between a check and the next change by someone who
 * may write the directory and delete there (not in a directory with the sticky bit) remains possible.
 */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.replace(
    path: FilePath,
    durability: Durability,
    block: WriteScope.() -> Outcome<R, Failure>,
): Outcome<R, Failure> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val opened = openedBeside(path)
    if (opened is Failure) return Outcome.failed(opened)
    val scope = opened as WriteScope
    val beside = scope.path
    // Set before every answer, so that only a throw or a cancellation reaches the clean-up in the finally.
    var settled = false
    try {
        val made =
            scope.block().fold({ it }, {
                settled = true
                return Outcome.failed(abandoned(scope, beside, it))
            })
        if (durability != Durability.InSystem) {
            val synced = syncedScope(scope, durability)
            if (synced is Failure) {
                settled = true
                return Outcome.failed(abandoned(scope, beside, synced))
            }
        }
        val closed = closedScope(scope)
        if (closed is Failure) {
            settled = true
            return Outcome.failed(abandoned(scope, beside, closed))
        }
        // A caller cancelled up to here keeps the old file; once the rename is asked for it is done, whatever happens to the caller.
        currentCoroutineContext().ensureActive()
        val renamed = movedFile(beside, path)
        if (renamed is Failure) {
            settled = true
            return Outcome.failed(abandoned(scope, beside, renamed))
        }
        settled = true
        if (durability != Durability.InSystem) {
            val named = syncedName(path, durability)
            if (named is Failure) return Outcome.failed(named)
        }
        return Outcome.ok(made)
    } finally {
        if (!settled) withContext(NonCancellable) { discarded(scope, beside) }
    }
}

/**
 * Ends a replace that failed for [why]: closes the new file and removes it, and answers [why], or [FileFailure.NewFileLeftBehind] when
 * it could not be removed, since that file stays and its caller must be told.
 */
@PublishedApi
internal suspend fun FileSystem.abandoned(
    scope: WriteScope,
    beside: FilePath,
    why: Failure,
): Failure =
    withContext(NonCancellable) { discarded(scope, beside) }.fold({ why }, { FileFailure.NewFileLeftBehind(beside, why, it) as Failure })

/** Closes [scope] and removes the new file [beside] of a replace that did not finish: [Unit], or why it could not be removed. */
@PublishedApi
internal suspend fun FileSystem.discarded(
    scope: WriteScope,
    beside: FilePath,
): Outcome<Unit, Failure> {
    scope.close().fold({ }, { })
    return engine.discardReplacement(beside)
}

/*
 * The suspending steps of the inline functions above answer `Any` (the scope, or the Failure), never a value-class Outcome that
 * the inline body folds with a non-local return: Kotlin (2.4.21 and 2.5.0 alike) mis-compiles that when the inline function is
 * inlined into another module and the call really suspends, reading the resumed answer back as an Outcome inside an Outcome.
 */
@PublishedApi
internal suspend fun FileSystem.openedRead(path: FilePath): Any = engine.openRead(path).fold({ BlockReads(it) }, { it })

@PublishedApi
internal suspend fun FileSystem.openedWrite(
    path: FilePath,
    create: Create,
): Any = engine.openWrite(path, create).fold({ BlockWrites(it) }, { it })

/** Makes a file beside [path], with the access of the file [path] leads to, under the first name of a replace's that is free. */
@PublishedApi
internal suspend fun FileSystem.openedBeside(path: FilePath): Any {
    var taken = 0
    while (true) {
        val beside = nameBeside(path, taken)
        if (beside !is FilePath) return beside
        // Not cancelled in between: only who has the open file removes it again.
        val opened = withContext(NonCancellable) { engine.openReplacement(beside, path).fold({ BlockWrites(it) }, { it }) }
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
    var name = path.name.startWithin(LONGEST_NAME - suffix.length) + suffix
    // A name of the longest size that ends in the suffix itself would be its own new file, written in place: one byte less.
    var room = LONGEST_NAME - suffix.length
    while (name == path.name) name = path.name.startWithin(--room) + suffix
    return when (val parent = path.parent) {
        is FilePathParent.Directory -> parent.path.resolve(name)
        FilePathParent.Unnamed, FilePathParent.NoneAboveRoot -> FilePath.of(name)
    }.fold({ it }, { it })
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
): Any = scope.sync(durability).fold({ Unit }, { it })

/** Makes the name [path] [durability] durable: [Unit], or the [FileFailure.NameNotDurable]. */
@PublishedApi
internal suspend fun FileSystem.syncedName(
    path: FilePath,
    durability: Durability,
): Any {
    val dir =
        when (val parent = path.parent) {
            is FilePathParent.Directory -> parent.path
            FilePathParent.Unnamed, FilePathParent.NoneAboveRoot -> FilePath.of(".").fold({ it }, { return it })
        }
    return syncDirectory(dir, durability).fold({ Unit }, { FileFailure.NameNotDurable(path, it) })
}

/** Closes [scope]: [Unit], or the [Failure] the system told, which can be the first word of bytes it could not store. */
@PublishedApi
internal suspend fun closedScope(scope: WriteScope): Any = closed { scope.close() }

/** As the [closedScope] of a [WriteScope]. */
@PublishedApi
internal suspend fun closedScope(scope: AppendScope): Any = closed { scope.close() }

private suspend fun closed(close: suspend () -> Outcome<Unit, Failure>): Any =
    withContext(NonCancellable) {
        close().fold({ Unit }, { it })
    }

/** The rename of a replace, whose caller must know whether it happened: the name it frees may be another replace's the moment after. */
@PublishedApi
internal suspend fun FileSystem.movedFile(
    from: FilePath,
    to: FilePath,
): Any = withContext(NonCancellable) { engine.moveReplacement(from, to).fold({ Unit }, { it }) }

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

/**
 * The bits (rwx of owner, group, others; 0777) a new file of a replace gets when its group is not the old file's: the owner's, and the
 * others' cut to what the old group had. The new group's members then get nothing, and the others (the old group's members among them)
 * no more than they had as the old group; with the group's bits left out and the others' as they were, a mode such as 0604 would let in
 * the old group that it shut out.
 */
internal fun bitsWithoutGroup(mode: Int): Int = (mode and OWNER_BITS) or ((mode and OTHERS_BITS) and (mode shr 3))

/** The bits of the owner alone (0700), what a new file of a replace is made with, before its owner and group are set. */
internal const val OWNER_BITS: Int = 448

/** The bits of the others (0007). */
internal const val OTHERS_BITS: Int = 7

/** What an engine finds at the file a replace replaces: nothing to copy from, or the [Kept] access (its bits, owner and group). */
internal sealed interface OldFile<out P> {
    /** No file, or no plain file: the new file is made as an ordinary one, and the move over it works or fails as it did. */
    data object Absent : OldFile<Nothing>

    class Kept<out P>(
        val permissions: P,
    ) : OldFile<P>
}
