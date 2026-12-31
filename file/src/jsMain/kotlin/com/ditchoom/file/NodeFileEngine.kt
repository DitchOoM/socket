@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Job
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Instant

internal val fs: dynamic get() = nodeModule("fs")

internal fun isNode(): Boolean =
    js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean

/**
 * Calls a Node callback-style `fs` function and answers its result, or the typed failure of its error. A cancelled caller waits
 * for the answer: the call cannot be taken back, and until it is over it uses the descriptor and the buffer.
 */
internal suspend fun call(
    at: FilePath,
    written: ByteCount = ByteCount.ZERO,
    start: (cb: dynamic) -> Unit,
): Outcome<dynamic, Failure> =
    suspendCoroutine { cont ->
        val cb: dynamic = { err: dynamic, result: dynamic ->
            if (err != null && err != undefined) {
                cont.resume(Outcome.failed(nodeFailure(err, at, written)))
            } else {
                cont.resume(Outcome.ok(result))
            }
        }
        try {
            start(cb)
        } catch (e: Throwable) {
            cont.resume(Outcome.failed(FileFailure.PlatformSaid(e.message.orEmpty())))
        }
    }

/** Closes [fd], the open file at [path], on libuv's threads: a network volume takes what was written now, and the event loop does not wait for it. */
internal suspend fun closed(
    fd: Int,
    path: FilePath,
): Outcome<Unit, Failure> = call(path) { cb -> fs.close(fd, cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })

internal fun errorName(err: dynamic): String = js("(err.code == null ? '' : String(err.code))") as String

private fun errorNumber(err: dynamic): Int = js("(err.errno == null ? 0 : Math.abs(err.errno))") as Int

/** libuv's error name for the error (`err.code`, from `uv_err_name`), mapped as the POSIX engine maps the number. */
internal fun nodeFailure(
    err: dynamic,
    at: FilePath,
    written: ByteCount,
): Failure =
    when (errorName(err)) {
        "ENOENT" -> FileFailure.NotFound(at)
        "EEXIST" -> FileFailure.AlreadyExists(at)
        "EACCES", "EPERM" -> FileFailure.AccessDenied(at)
        "EISDIR" -> FileFailure.WrongKind(at, FileKind.Directory)
        "ENOTDIR" -> FileFailure.WrongKind(at, FileKind.File)
        "ENOTEMPTY" -> FileFailure.NotEmpty(at)
        "EROFS" -> FileFailure.ReadOnlyVolume
        "ENOSPC", "EDQUOT" -> FileFailure.NoSpace(written)
        "EMFILE" -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.Process))
        "ENFILE" -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.System))
        "EXDEV" -> FileFailure.CrossDevice(at, at)
        else -> FileFailure.Os(OsCode(errorNumber(err)))
    }

internal fun kindOf(stats: dynamic): FileKind =
    when {
        stats.isFile() as Boolean -> FileKind.File
        stats.isDirectory() as Boolean -> FileKind.Directory
        else -> FileKind.Other
    }

/** Read, write and execute of owner, group and others (0777); setuid, setgid and sticky are not carried to new content. */
private const val PERMISSION_BITS: Int = 511

/** The mode, owner and group of the file a replace replaces. */
private class Access(
    val mode: Int,
    val uid: Int,
    val gid: Int,
)

/** The Node engine: `fs` callbacks, which libuv runs on its thread pool, so no call runs on the event loop's thread. */
@ExperimentalIoApi
internal class NodeFileEngine(
    private val memory: BufferFactory = BufferPool.io,
) : FileEngine {
    private fun flags(create: Create): Int {
        val c = fs.constants
        return when (create) {
            Create.IfMissing -> c.O_CREAT as Int
            Create.New -> (c.O_CREAT as Int) or (c.O_EXCL as Int)
            Create.Existing -> 0
        }
    }

    /** Whether opening with [mode] makes the file, which must not exist: the call that made it is the one that removes it again. */
    private fun made(mode: Int): Boolean = (mode and (fs.constants.O_CREAT as Int)) != 0 && (mode and (fs.constants.O_EXCL as Int)) != 0

    /** Removes the file at [path] on the thread pool, as the clean-up of a failed open: what it cannot remove is told to nobody else. */
    private suspend fun removed(path: FilePath): Outcome<Unit, Failure> =
        call(path) { cb -> fs.unlink(path.text, cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })

    private suspend fun openFd(
        path: FilePath,
        mode: Int,
        permissions: Int = 420,
    ): Outcome<Int, Failure> {
        val fd = call(path) { cb -> fs.open(path.text, mode, permissions, cb) }.fold({ it as Int }, { return Outcome.failed(it) })
        val stats =
            call(path) { cb -> fs.fstat(fd, cb) }.fold({ it }, { why ->
                closed(fd, path).fold({ }, { })
                // A file this call made (exclusive creation) is not left behind by the failure.
                if (made(mode)) removed(path)
                return Outcome.failed(why)
            })
        if (kindOf(stats) == FileKind.Directory) {
            closed(fd, path).fold({ }, { })
            return Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
        }
        return Outcome.ok(fd)
    }

    override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> =
        openFd(
            path,
            fs.constants.O_RDONLY as Int,
        ).fold({ Outcome.ok(NodeReadScope(path, it, memory) as ReadScope) }, { Outcome.failed(it) }).asFileNotOpened()

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope, FileNotOpened> =
        openFd(path, (fs.constants.O_RDWR as Int) or flags(create))
            .fold({
                Outcome.ok(NodeWriteScope(path, it, memory) as WriteScope)
            }, { Outcome.failed(it) })
            .asFileNotOpened()

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, FileNotOpened> = openReplacementAnswered(path, of).asFileNotOpened()

    private suspend fun openReplacementAnswered(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, Failure> {
        // The new file of a replace has the old file's access from its creation (see FileSystem.replace): made with its owner's
        // and others' bits, then given its owner and group, then the group's bits, so it is never wider.
        val old = keptAccess(of).fold({ it }, { return Outcome.failed(it) })
        val flags = (fs.constants.O_RDWR as Int) or flags(Create.New)
        val fd =
            when (old) {
                is OldFile.Absent -> openFd(path, flags)
                is OldFile.Kept -> openFd(path, flags, old.permissions.mode and OWNER_BITS)
            }.fold({ it }, { return Outcome.failed(it) })
        if (old is OldFile.Kept) {
            keepAccess(fd, old.permissions, of).fold({ }, { why ->
                // On the thread pool, not the event loop's thread, and a failure of either is not thrown.
                closed(fd, path).fold({ }, { })
                removed(path).fold({ }, { })
                return Outcome.failed(why)
            })
        }
        return Outcome.ok(NodeWriteScope(path, fd, memory) as WriteScope)
    }

    /** The bits, owner and group of the file [old] leads to, to give its replacement; none when it is no plain file or not there. */
    private suspend fun keptAccess(old: FilePath): Outcome<OldFile<Access>, Failure> {
        val stats =
            call(old) { cb -> fs.stat(old.text, cb) }.fold({ it }, {
                return if (it is FileFailure.NotFound) Outcome.ok(OldFile.Absent) else Outcome.failed(it)
            })
        if (!(stats.isFile() as Boolean)) return Outcome.ok(OldFile.Absent)
        val mode = (stats.mode as Number).toInt() and PERMISSION_BITS
        return Outcome.ok(OldFile.Kept(Access(mode, (stats.uid as Number).toInt(), (stats.gid as Number).toInt())))
    }

    /**
     * Gives the open new file [fd] the owner, group and bits of [old], asking for a change only where the file differs and
     * judging the answer by what the file has afterwards, so a volume that keeps no real owners or bits (vfat, SMB, shared
     * storage) works as long as the file is not wider than the old one was: an owner that cannot be kept, or bits wider than
     * asked, are [FileFailure.AccessDenied]; a group that cannot be kept leaves the group's bits out.
     */
    private suspend fun keepAccess(
        fd: Int,
        old: Access,
        at: FilePath,
    ): Outcome<Unit, Failure> {
        var now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        if (now.uid != old.uid) {
            call(at) { cb -> fs.fchown(fd, old.uid, old.gid, cb) }.fold({ }, { })
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
            if (now.uid != old.uid) return Outcome.failed(FileFailure.AccessDenied(at))
        } else if (now.gid != old.gid) {
            call(at) { cb -> fs.fchown(fd, old.uid, old.gid, cb) }.fold({ }, { })
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        }
        val want = if (now.gid == old.gid) old.mode else bitsWithoutGroup(old.mode)
        if (now.mode != want) {
            call(at) { cb -> fs.fchmod(fd, want, cb) }.fold({ }, { })
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        }
        // Narrower is fine, wider than the old file gave is not, whether the system refused or only did nothing.
        if (now.mode and want.inv() != 0) return Outcome.failed(FileFailure.AccessDenied(at))
        return Outcome.Ok
    }

    private suspend fun accessOf(
        fd: Int,
        at: FilePath,
    ): Outcome<Access, Failure> =
        call(at) { cb -> fs.fstat(fd, cb) }.fold(
            { Outcome.ok(Access((it.mode as Number).toInt() and PERMISSION_BITS, (it.uid as Number).toInt(), (it.gid as Number).toInt())) },
            { Outcome.failed(it) },
        )

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope, FileNotOpened> =
        openAppend(path, create, fs.constants.O_RDWR as Int)
            .fold({ Outcome.ok(it) }, { why ->
                // Reading is only how the place of an append is found when somebody else appends too (NodeAppendScope).
                if (why is FileFailure.AccessDenied) openAppend(path, create, fs.constants.O_WRONLY as Int) else Outcome.failed(why)
            })
            .asFileNotOpened()

    private suspend fun openAppend(
        path: FilePath,
        create: Create,
        mode: Int,
    ): Outcome<AppendScope, Failure> {
        val fd = openFd(path, mode or (fs.constants.O_APPEND as Int) or flags(create)).fold({ it }, { return Outcome.failed(it) })
        val size =
            sizeOf(path, fd).fold({ it }, { why ->
                closed(fd, path).fold({ }, { })
                return Outcome.failed(why)
            })
        return Outcome.ok(NodeAppendScope(path, fd, size, memory))
    }

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead> =
        call(path) { cb -> fs.stat(path.text, js("({bigint: true})"), cb) }
            .fold(
                { s ->
                    val nanos = js("String(s.mtimeNs)").unsafeCast<String>().toLong()
                    val modified = Instant.fromEpochSeconds(nanos.floorDiv(NANOS), nanos.mod(NANOS))
                    Outcome.ok(FileMetadata(js("String(s.size)").unsafeCast<String>().toLong().bytes, kindOf(s), modified))
                },
                { Outcome.failed(it) },
            ).asPathNotRead()

    override suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged> =
        createDirectoriesAnswered(path).asPathNotChanged()

    private suspend fun createDirectoriesAnswered(path: FilePath): Outcome<Unit, Failure> {
        val options: dynamic = js("({recursive: true})")
        return call(path) { cb -> fs.mkdir(path.text, options, cb) }.fold({ Outcome.Ok }, {
            // mkdir -p over a file answers EEXIST (or ENOTDIR above it): both are a file where a directory was needed.
            if (it is FileFailure.AlreadyExists) Outcome.failed(FileFailure.WrongKind(path, FileKind.File)) else Outcome.failed(it)
        })
    }

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, PathNotChanged> = deleteAnswered(path, missing).asPathNotChanged()

    private suspend fun deleteAnswered(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, Failure> {
        val stats =
            call(path) { cb -> fs.lstat(path.text, cb) }.fold({ it }, {
                return if (it is FileFailure.NotFound && missing == Missing.Ignore) Outcome.Ok else Outcome.failed(it)
            })
        val dir = stats.isDirectory() as Boolean
        return call(
            path,
        ) { cb -> if (dir) fs.rmdir(path.text, cb) else fs.unlink(path.text, cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })
    }

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> = moveAnswered(from, to).asPathNotChanged()

    private suspend fun moveAnswered(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, Failure> {
        if (platformName() == "win32") mayBeMovedOnWindows(from, to).fold({ }, { return Outcome.failed(it) })
        return call(from) { cb -> fs.rename(from.text, to.text, cb) }.fold({ Outcome.Ok }, {
            val why = if (platformName() == "win32") obstacleOnWindows(it, atEnd(from), atEnd(to), to) { hasEntries(to) } else it
            Outcome.failed(if (why is FileFailure.CrossDevice) FileFailure.CrossDevice(from, to) else why.ofMoveTo(to))
        })
    }

    /**
     * Refuses the move of a directory [from] to a path [to] that has something else, which Windows does not: libuv renames with `MoveFileEx`'s
     * replace flag (`fs__rename`, libuv 1.x in Node 20 to 24), and that puts a directory over a file, which is gone. Node has no rename without the
     * flag and no other call that moves a directory and refuses by itself, so this looks first, and a file that another program makes at [to]
     * between the look and the rename is lost ([FileSystem.move] says so). What cannot be looked at is not moved.
     */
    private suspend fun mayBeMovedOnWindows(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, Failure> {
        when (val what = lookedAt(from)) {
            FileKind.Directory -> Unit
            is Failure -> return Outcome.failed(what)
            else -> return Outcome.Ok
        }
        return when (val there = lookedAt(to)) {
            FileKind.Directory, is FileFailure.NotFound -> Outcome.Ok
            is Failure -> Outcome.failed(there)
            else -> Outcome.failed(FileFailure.WrongKind(to, FileKind.File))
        }
    }

    private suspend fun atEnd(path: FilePath): AtEnd =
        when (lookedAt(path)) {
            FileKind.Directory -> AtEnd.Directory
            is FileKind -> AtEnd.Other
            is FileFailure.NotFound -> AtEnd.Nothing
            else -> AtEnd.Unreadable
        }

    private suspend fun hasEntries(directory: FilePath): Boolean =
        call(directory) { cb -> fs.readdir(directory.text, cb) }.fold({ (it.length as Int) > 0 }, { false })

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, PathNotRead> = listEachAnswered(dir, block).asPathNotRead()

    private suspend fun listEachAnswered(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, Failure> {
        val options: dynamic = js("({withFileTypes: true})")
        val entries =
            call(dir) { cb -> fs.readdir(dir.text, options, cb) }.fold({ it }, {
                // Where a volume names no kinds Node looks at each entry itself, and one deleted meanwhile fails its whole call.
                return if (it is FileFailure.NotFound) listOneByOne(dir, block) else Outcome.failed(it)
            })
        val count = entries.length as Int
        for (i in 0 until count) {
            val entry = entries[i]
            val name = entry.name as String
            val kind =
                when {
                    entry.isFile() as Boolean -> FileKind.File
                    entry.isDirectory() as Boolean -> FileKind.Directory
                    else -> FileKind.Other
                }
            val child = FilePath.of(if (dir.text.endsWith("/")) dir.text + name else dir.text + "/" + name)
            block(child.fold({ it }, { return Outcome.failed(it) }), kind)
        }
        return Outcome.Ok
    }

    private suspend fun listOneByOne(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, Failure> {
        val names = call(dir) { cb -> fs.readdir(dir.text, cb) }.fold({ it }, { return Outcome.failed(it) })
        for (i in 0 until (names.length as Int)) {
            val name = names[i] as String
            val child =
                FilePath
                    .of(
                        if (dir.text.endsWith("/")) dir.text + name else dir.text + "/" + name,
                    ).fold({ it }, { return Outcome.failed(it) })
            val looked = lookedAt(child)
            if (looked is FileKind) {
                block(child, looked)
            } else if (looked !is FileFailure.NotFound) {
                return Outcome.failed(looked as Failure)
            }
        }
        return Outcome.Ok
    }

    /** The [FileKind] of what is at [path], or the Failure. */
    private suspend fun lookedAt(path: FilePath): Any = call(path) { cb -> fs.lstat(path.text, cb) }.fold({ kindOf(it) }, { it })

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, DirectoryNotSynced> = syncDirectoryAnswered(dir, durability).asDirectoryNotSynced()

    private suspend fun syncDirectoryAnswered(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, Failure> {
        if (durability == Durability.InSystem) return Outcome.ok(durability)
        val stats = call(dir) { cb -> fs.stat(dir.text, cb) }.fold({ it }, { return Outcome.failed(it) })
        if (kindOf(stats) != FileKind.Directory) return Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
        if (platformName() == "win32") return Outcome.failed(FileFailure.Unsupported(FileFeature.DirectorySync))
        val fd = call(dir) { cb -> fs.open(dir.text, fs.constants.O_RDONLY, cb) }.fold({ it as Int }, { return Outcome.failed(it) })
        // fsync for both levels: fdatasync may leave out metadata, and a directory is nothing else.
        val synced =
            call(
                dir,
            ) { cb -> fs.fsync(fd, cb) }.fold({ Outcome.ok(volumeKeeps(dir)) }, { Outcome.failed(FileFailure.SyncFailed(it)) })
        closed(fd, dir).fold({ }, { })
        return synced
    }

    override fun withBufferFactory(factory: BufferFactory): FileEngine = NodeFileEngine(factory)

    override suspend fun lock(path: FilePath): Outcome<FileLock, FileNotOpened> = nodeLock(path).asFileNotOpened()
}

/**
 * What `fs.fsync` reaches at [path] when it does not fail. On a Mac libuv falls back to `F_BARRIERFSYNC` and a plain `fsync` whenever
 * `F_FULLFSYNC` fails, and does not say so (`uv__fs_fsync`): only a volume of the kind the system itself is on counts.
 */
private fun volumeKeeps(path: FilePath): Durability {
    if (platformName() != "darwin") return Durability.OnDisk
    val isLikeTheSystems =
        try {
            fs.statfsSync(path.text).type == fs.statfsSync("/").type
        } catch (_: Throwable) {
            // Nothing is at the path any more: the file is still open and its volume is not known.
            false
        }
    return if (isLikeTheSystems) Durability.OnDisk else Durability.InSystem
}

/** An open descriptor, closed once no call is using it (a reused descriptor number would read another file). */
private open class NodeHandle(
    val path: FilePath,
    val fd: Int,
) {
    private var inFlight = 0
    private var closing = false

    suspend inline fun <T> use(op: () -> Outcome<T, Failure>): Outcome<T, Failure> {
        if (closing) return Outcome.failed(FileFailure.Closed)
        inFlight++
        try {
            return op()
        } finally {
            inFlight--
            if (closing && inFlight == 0) release().fold({ }, { })
        }
    }

    private suspend fun release(): Outcome<Unit, Failure> = closed(fd, path)

    /** What the system said to the close, when no call was under way: with one, the descriptor goes when the last of them returns. */
    suspend fun closeHandle(): Outcome<Unit, Failure> {
        if (closing) return Outcome.Ok
        closing = true
        return if (inFlight == 0) release() else Outcome.Ok
    }

    private var last: Job = Job().apply { complete() }

    /** Runs [op] once every call given here before it is over: this file's appends and syncs, which must come one after another. */
    suspend fun <T> inOrder(op: suspend () -> Outcome<T, Failure>): Outcome<T, Failure> {
        val before = last
        val mine = Job()
        last = mine
        try {
            before.join()
            return op()
        } finally {
            // Also when this caller was cancelled while it waited: the ones after it still wait for the ones before it.
            before.invokeOnCompletion { mine.complete() }
        }
    }

    val syncs = SyncRecord()

    suspend fun syncNow(durability: Durability): Outcome<Durability, Failure> =
        syncs.soFar().fold({ syncs.settle(durability, syncDescriptor(durability)) }, { Outcome.failed(it) })

    /** What a sync that did not fail reached on this file's volume; asked of it once. */
    private val reached: Durability by lazy { volumeKeeps(path) }

    private suspend fun syncDescriptor(durability: Durability): Outcome<Durability, Failure> =
        use {
            when (durability) {
                Durability.InSystem -> Outcome.ok(durability)
                // libuv's fdatasync and fsync both flush the drive on Apple (F_FULLFSYNC), which is more than Ordered asks.
                Durability.Ordered -> call(path) { cb -> fs.fdatasync(fd, cb) }.fold({ Outcome.ok(reached) }, { Outcome.failed(it) })
                Durability.OnDisk -> call(path) { cb -> fs.fsync(fd, cb) }.fold({ Outcome.ok(reached) }, { Outcome.failed(it) })
            }
        }
}

private open class NodeReadScope(
    path: FilePath,
    fd: Int,
    final override val bufferFactory: BufferFactory,
) : NodeHandle(path, fd),
    ReadScope {
    override suspend fun size(): Outcome<ByteCount, FileNotRead> =
        use {
            call(path) { cb -> fs.fstat(fd, cb) }.fold({ Outcome.ok((it.size as Number).toLong().bytes) }, { Outcome.failed(it) })
        }.asFileNotRead()

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead> =
        (if (into.hasRemaining()) intoMemory(into, bufferFactory) { readInto(it, at) } else Outcome.ok(ReadAt.NoRoom)).asFileNotRead()

    private suspend fun readInto(
        into: WriteBuffer,
        at: FilePosition,
    ): Outcome<ReadAt, Failure> =
        use {
            val room = into.remaining()
            val view = (into as ReadBuffer).asUint8Array(into.position(), room)
            val position = at.fromStart.toDouble()
            readUninterrupted { cb -> fs.read(fd, view, 0, room, position, cb) }.fold({ got ->
                val n = got as Int
                if (n == 0) {
                    Outcome.ok(ReadAt.End)
                } else {
                    into.position(into.position() + n)
                    Outcome.ok(ReadAt.got(n))
                }
            }, { Outcome.failed(it) })
        }

    /** libuv makes every call again that a signal interrupted, but a read. */
    private suspend fun readUninterrupted(start: (cb: dynamic) -> Unit): Outcome<dynamic, Failure> {
        while (true) {
            val answer = call(path, start = start)
            if (!answer.fold({ false }, { it is FileFailure.Os && it.code == INTERRUPTED })) return answer
        }
    }

    override suspend fun close(): Outcome<Unit, FileNotClosed> = closeHandle().asFileNotClosed()
}

/** `EINTR`, the same number on every Unix. */
private val INTERRUPTED = OsCode(4)

private const val NANOS = 1_000_000_000L

private class NodeWriteScope(
    path: FilePath,
    fd: Int,
    memory: BufferFactory,
) : NodeReadScope(path, fd, memory),
    WriteScope {
    override suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount, FileNotWritten> =
        use {
            syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
            val total = from.remaining()
            var done = 0
            while (done < total) {
                val view = from.asUint8Array(from.position() + done, total - done)
                val position = (at.fromStart + done).toDouble()
                val n =
                    call(path, done.bytes) { cb -> fs.write(fd, view, 0, total - done, position, cb) }
                        .fold({ r -> r as Int }, { why ->
                            from.position(from.position() + done)
                            return@use Outcome.failed(why)
                        })
                done += n
            }
            from.position(from.position() + done)
            Outcome.ok(done.bytes)
        }.asFileNotWritten()

    override suspend fun truncate(to: ByteCount): Outcome<Unit, FileNotWritten> =
        use {
            syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
            call(path) { cb -> fs.ftruncate(fd, to.inWholeBytes.toDouble(), cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })
        }.asFileNotWritten()

    override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
        inOrder { syncNow(durability) }.asFileNotSynced()
}

private suspend fun sizeOf(
    path: FilePath,
    fd: Int,
): Outcome<Long, Failure> = call(path) { cb -> fs.fstat(fd, cb) }.fold({ Outcome.ok((it.size as Number).toLong()) }, { Outcome.failed(it) })

private class NodeAppendScope(
    path: FilePath,
    fd: Int,
    /** The end of the file after this scope's last append, if nobody else has added to it. */
    private var end: Long,
    private val memory: BufferFactory,
) : NodeHandle(path, fd),
    AppendScope {
    override suspend fun append(
        from: ReadBuffer,
        durability: Durability,
    ): Outcome<FilePosition, FileNotAppended> = append(listOf(from), durability)

    override suspend fun append(
        from: List<ReadBuffer>,
        durability: Durability,
    ): Outcome<FilePosition, FileNotAppended> =
        inOrder {
            use {
                syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
                var landed = end
                var done = 0L
                while (true) {
                    val views = js("[]")
                    for (buffer in from) if (buffer.hasRemaining()) views.push(buffer.asUint8Array())
                    if (views.length as Int == 0) break
                    // O_APPEND: no position, each write lands at the end. libuv hands the system IOV_MAX of them at a time.
                    var left =
                        call(path, done.bytes) { cb -> fs.writev(fd, views, cb) }
                            .fold({ r -> r as Int }, { why ->
                                return@use Outcome.failed(appendFailure(FilePosition.endOf(landed.bytes), done.bytes, why))
                            })
                    val isFirst = done == 0L
                    done += left
                    if (isFirst) {
                        landed =
                            began(left).fold({ it }, { why ->
                                return@use Outcome.failed(appendFailure(FilePosition.endOf(landed.bytes), done.bytes, why))
                            })
                    }
                    for (buffer in from) {
                        val step = minOf(left, buffer.remaining())
                        buffer.position(buffer.position() + step)
                        left -= step
                    }
                }
                if (done == 0L) landed = sizeOf(path, fd).fold({ it }, { return@use Outcome.failed(it) })
                end = landed + done
                val at = FilePosition.endOf(landed.bytes)
                syncNow(durability)
                    .fold({ Outcome.ok(at) }, { Outcome.failed(appendFailure(at, done.bytes, it)) })
            }
        }.asFileNotAppended()

    /**
     * Where the write that just stored [stored] bytes began. When the file grew by exactly those since this scope's last append, nobody
     * else wrote. (A file somebody cuts while others append to it has no places that stay true.) Otherwise the descriptor's cursor, which
     * stands right behind the write, knows; Node does not tell it, so the way from it to the end is read and counted.
     */
    private suspend fun began(stored: Int): Outcome<Long, Failure> {
        var size = sizeNow()
        if (size is Failure) return Outcome.failed(size)
        if (size == end + stored) return Outcome.ok(end)
        val scrap = memory.allocate(SCRAP.bytes)
        try {
            val view = scrap.asUint8Array(0, SCRAP)
            var behind = 0L
            while (true) {
                val got = readOn(view)
                if (got is Failure) return Outcome.failed(got)
                behind += got as Int
                val now = sizeNow()
                if (now is Failure) return Outcome.failed(now)
                // The end was reached, and it is still the same one.
                if (got == 0 && now == size) return Outcome.ok(now as Long - behind - stored)
                size = now
            }
        } finally {
            scrap.freeIfNeeded()
        }
    }

    // The value or the Failure, not an Outcome held across the loop above: rule X of CoreDefaultsCheck.
    private suspend fun sizeNow(): Any = sizeOf(path, fd).fold({ it }, { it })

    /** Reads from the descriptor's cursor on into [view]: how many bytes, or the Failure. */
    private suspend fun readOn(view: dynamic): Any = call(path) { cb -> fs.read(fd, view, 0, SCRAP, null, cb) }.fold({ it as Int }, { it })

    override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
        inOrder { syncNow(durability) }.asFileNotSynced()

    override suspend fun close(): Outcome<Unit, FileNotClosed> = closeHandle().asFileNotClosed()

    private companion object {
        const val SCRAP = 64 * 1024
    }
}

/** `process.platform`: `linux`, `darwin`, `win32`. */
internal fun platformName(): String = js("process.platform") as String

private val system: FileSystem by lazy { FileSystem(if (isNode()) NodeFileEngine() else UnsupportedFileEngine) }

@ExperimentalIoApi
actual val FileSystem.Companion.System: FileSystem get() = system
