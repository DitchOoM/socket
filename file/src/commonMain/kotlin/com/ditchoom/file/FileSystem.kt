package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Instant

/**
 * The files of one machine, behind a value a program is handed rather than reaches for: a test is given a
 * `FakeFileSystem` (in `io-testkit`) and runs with no disk. Every call is `suspend`, answers a typed [Outcome] and never
 * blocks the caller's thread, so it is safe from an Android main thread. A call a platform cannot do answers
 * [FileFailure.Unsupported], never an exception.
 *
 * What a file is opened for is in the type of what the open returns ([ReadScope], [WriteScope], [AppendScope]): writing a
 * handle opened to read does not compile. Close what you open, or use [read], [write] and [append], which close for you.
 *
 * Implemented by this library's engines and fakes; there is no `System` here yet, and none will exist on a platform whose
 * engine is missing.
 */
@ExperimentalIoApi
interface FileSystem {
    /** Opens the file at [path] to read. */
    suspend fun openRead(path: FilePath): Outcome<ReadScope>

    /** Opens the file at [path] to read and to write at positions of the caller's choosing. */
    suspend fun openWrite(
        path: FilePath,
        create: Create = Create.IfMissing,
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

    /**
     * The one safe way to replace a file whole (a store's record, a cache entry): [block] writes a new file beside [path],
     * and only when it answers ok is that file made [durability] durable and renamed over [path], so a reader sees the old
     * file or the new one, never half of either. When [block] fails or throws, [path] is untouched and the new file is
     * removed. One replace of a path at a time: a second meets [FileFailure.AlreadyExists] on the new file's name. An engine
     * that can also makes the directory entry durable; this default does not.
     */
    suspend fun <R> replace(
        path: FilePath,
        durability: Durability,
        block: suspend (WriteScope) -> Outcome<R>,
    ): Outcome<R> {
        val parent = path.parent
        val beside =
            (if (parent == null) FilePath.of("${path.name}$REPLACING") else parent.resolve("${path.name}$REPLACING"))
                .fold({ it }, { return Outcome.failed(it) })
        val file = openWrite(beside, Create.New).fold({ it }, { return Outcome.failed(it) })
        var moved = false
        try {
            val made = block(file).fold({ it }, { return Outcome.failed(it) })
            if (durability != Durability.None) file.sync(durability).fold({ }, { return Outcome.failed(it) })
            file.close()
            move(beside, path).fold({ moved = true }, { return Outcome.failed(it) })
            return Outcome.ok(made)
        } finally {
            withContext(NonCancellable) {
                file.close()
                if (!moved) delete(beside, Missing.Ignore).fold({ }, { })
            }
        }
    }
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

private const val REPLACING = ".replacing"

/** Opens [path] to read, runs [block] and closes it, however [block] ends. */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.read(
    path: FilePath,
    block: (ReadScope) -> R,
): Outcome<R> {
    val file = openRead(path).fold({ it }, { return Outcome.failed(it) })
    try {
        return Outcome.ok(block(file))
    } finally {
        withContext(NonCancellable) { file.close() }
    }
}

/** Opens [path] to read and write, runs [block] and closes it, however [block] ends. */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.write(
    path: FilePath,
    create: Create = Create.IfMissing,
    block: (WriteScope) -> R,
): Outcome<R> {
    val file = openWrite(path, create).fold({ it }, { return Outcome.failed(it) })
    try {
        return Outcome.ok(block(file))
    } finally {
        withContext(NonCancellable) { file.close() }
    }
}

/** Opens [path] to append, runs [block] and closes it, however [block] ends. */
@ExperimentalIoApi
suspend inline fun <R> FileSystem.append(
    path: FilePath,
    create: Create = Create.IfMissing,
    block: (AppendScope) -> R,
): Outcome<R> {
    val file = openAppend(path, create).fold({ it }, { return Outcome.failed(it) })
    try {
        return Outcome.ok(block(file))
    } finally {
        withContext(NonCancellable) { file.close() }
    }
}

/** An outcome of an outcome, as a block form of a call that itself answers one, made one. */
@ExperimentalIoApi
fun <R> Outcome<Outcome<R>>: Outcome<R> = fold({ it }, { Outcome.failed(it) })
