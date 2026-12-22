@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.Instant

private val fs: dynamic get() = nodeModule("fs")

private fun isNode(): Boolean = js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean

/** Calls a Node callback-style `fs` function and answers its result, or the typed failure of its error. */
private suspend fun call(
    at: FilePath,
    written: ByteCount = ByteCount.ZERO,
    start: (cb: dynamic) -> Unit,
): Outcome<dynamic> =
    suspendCancellableCoroutine { cont ->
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

private fun errorName(err: dynamic): String = js("(err.code == null ? '' : String(err.code))") as String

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

private fun kindOf(stats: dynamic): FileKind =
    when {
        stats.isFile() as Boolean -> FileKind.File
        stats.isDirectory() as Boolean -> FileKind.Directory
        else -> FileKind.Other
    }

/** Read, write and execute of owner, group and others (0777); setuid, setgid and sticky are not carried to new content. */
private const val PERMISSION_BITS: Int = 511

/** Owner and others, no group (0707). */
private const val WITHOUT_GROUP: Int = 455

/** The mode, owner and group of the file a replace replaces. */
private class Access(
    val mode: Int,
    val uid: Int,
    val gid: Int,
)

/** The Node engine: `fs` callbacks, which libuv runs on its thread pool, so no call runs on the event loop's thread. */
@ExperimentalIoApi
internal class NodeFileEngine : FileEngine {
    private fun flags(create: Create): Int {
        val c = fs.constants
        return when (create) {
            Create.IfMissing -> c.O_CREAT as Int
            Create.New -> (c.O_CREAT as Int) or (c.O_EXCL as Int)
            Create.Existing -> 0
        }
    }

    private suspend fun openFd(
        path: FilePath,
        mode: Int,
        permissions: Int = 420,
    ): Outcome<Int> {
        val fd = call(path) { cb -> fs.open(path.text, mode, permissions, cb) }.fold({ it as Int }, { return Outcome.failed(it) })
        val stats =
            call(path) { cb -> fs.fstat(fd, cb) }.fold({ it }, { why ->
                fs.closeSync(fd)
                return Outcome.failed(why)
            })
        if (kindOf(stats) == FileKind.Directory) {
            fs.closeSync(fd)
            return Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
        }
        return Outcome.ok(fd)
    }

    override suspend fun openRead(path: FilePath): Outcome<ReadScope> =
        openFd(path, fs.constants.O_RDONLY as Int).fold({ Outcome.ok(NodeReadScope(path, it) as ReadScope) }, { Outcome.failed(it) })

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope> =
        openFd(path, (fs.constants.O_RDWR as Int) or flags(create)).fold({
            Outcome.ok(NodeWriteScope(path, it) as WriteScope)
        }, { Outcome.failed(it) })

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope> {
        // The new file of a replace has the old file's access from its creation (see FileSystem.replace): made with its owner's
        // and others' bits, then given its owner and group, then the group's bits, so it is never wider.
        val old = keptAccess(of).fold({ it }, { return Outcome.failed(it) })
        val flags = (fs.constants.O_RDWR as Int) or flags(Create.New)
        val fd =
            when (old) {
                is OldFile.Absent -> openFd(path, flags)
                is OldFile.Kept -> openFd(path, flags, old.permissions.mode and WITHOUT_GROUP)
            }.fold({ it }, { return Outcome.failed(it) })
        if (old is OldFile.Kept) {
            keepAccess(fd, old.permissions, of).fold({ }, { why ->
                fs.closeSync(fd)
                fs.unlinkSync(path.text)
                return Outcome.failed(why)
            })
        }
        return Outcome.ok(NodeWriteScope(path, fd) as WriteScope)
    }

    /** The bits, owner and group of the file [old] leads to, to give its replacement; none when it is no plain file or not there. */
    private suspend fun keptAccess(old: FilePath): Outcome<OldFile<Access>> {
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
    ): Outcome<Unit> {
        var now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        if (now.uid != old.uid) {
            call(at) { cb -> fs.fchown(fd, old.uid, old.gid, cb) }.fold({ }, { })
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
            if (now.uid != old.uid) return Outcome.failed(FileFailure.AccessDenied(at))
        } else if (now.gid != old.gid) {
            call(at) { cb -> fs.fchown(fd, old.uid, old.gid, cb) }.fold({ }, { })
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        }
        val want = if (now.gid == old.gid) old.mode else old.mode and WITHOUT_GROUP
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
    ): Outcome<Access> =
        call(at) { cb -> fs.fstat(fd, cb) }.fold(
            { Outcome.ok(Access((it.mode as Number).toInt() and PERMISSION_BITS, (it.uid as Number).toInt(), (it.gid as Number).toInt())) },
            { Outcome.failed(it) },
        )

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope> =
        openFd(path, (fs.constants.O_WRONLY as Int) or (fs.constants.O_APPEND as Int) or flags(create))
            .fold({ Outcome.ok(NodeAppendScope(path, it) as AppendScope) }, { Outcome.failed(it) })

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata> =
        call(path) { cb -> fs.stat(path.text, cb) }.fold(
            { s ->
                Outcome.ok(
                    FileMetadata(
                        (s.size as Number).toLong().bytes,
                        kindOf(s),
                        Instant.fromEpochMilliseconds((s.mtimeMs as Number).toLong()),
                    ),
                )
            },
            { Outcome.failed(it) },
        )

    override suspend fun createDirectories(path: FilePath): Outcome<Unit> {
        val options: dynamic = js("({recursive: true})")
        return call(path) { cb -> fs.mkdir(path.text, options, cb) }.fold({ Outcome.Ok }, {
            // mkdir -p over a file answers EEXIST (or ENOTDIR above it): both are a file where a directory was needed.
            if (it is FileFailure.AlreadyExists) Outcome.failed(FileFailure.WrongKind(path, FileKind.File)) else Outcome.failed(it)
        })
    }

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit> {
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
    ): Outcome<Unit> =
        call(from) { cb -> fs.rename(from.text, to.text, cb) }.fold({ Outcome.Ok }, {
            Outcome.failed(if (it is FileFailure.CrossDevice) FileFailure.CrossDevice(from, to) else it)
        })

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit> {
        val options: dynamic = js("({withFileTypes: true})")
        val entries = call(dir) { cb -> fs.readdir(dir.text, options, cb) }.fold({ it }, { return Outcome.failed(it) })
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
}

/** An open descriptor, closed once no call is using it (a reused descriptor number would read another file). */
private open class NodeHandle(
    val path: FilePath,
    val fd: Int,
) {
    private var inFlight = 0
    private var closing = false

    suspend inline fun <T> use(op: () -> Outcome<T>): Outcome<T> {
        if (closing) return Outcome.failed(FileFailure.Closed)
        inFlight++
        try {
            return op()
        } finally {
            inFlight--
            if (closing && inFlight == 0) release()
        }
    }

    fun release() {
        fs.closeSync(fd)
    }

    fun closeHandle() {
        if (closing) return
        closing = true
        if (inFlight == 0) release()
    }

    suspend fun syncNow(durability: Durability): Outcome<Unit> =
        use {
            when (durability) {
                Durability.None -> Outcome.Ok
                // libuv's fdatasync and fsync both flush the drive on Apple (F_FULLFSYNC), which is more than Ordered asks.
                Durability.Ordered -> call(path) { cb -> fs.fdatasync(fd, cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })
                Durability.Flushed -> call(path) { cb -> fs.fsync(fd, cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) })
            }
        }
}

private open class NodeReadScope(
    path: FilePath,
    fd: Int,
) : NodeHandle(path, fd),
    ReadScope {
    override suspend fun size(): Outcome<ByteCount> =
        use { call(path) { cb -> fs.fstat(fd, cb) }.fold({ Outcome.ok((it.size as Number).toLong().bytes) }, { Outcome.failed(it) }) }

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt> =
        use {
            val room = into.remaining()
            val view = (into as ReadBuffer).asUint8Array(into.position(), room)
            val position = at.fromStart.toDouble()
            call(path) { cb -> fs.read(fd, view, 0, room, position, cb) }.fold({ got ->
                val n = got as Int
                if (n == 0) {
                    Outcome.ok(ReadAt.End)
                } else {
                    into.position(into.position() + n)
                    Outcome.ok(ReadAt.got(n))
                }
            }, { Outcome.failed(it) })
        }

    override suspend fun close() = closeHandle()
}

private class NodeWriteScope(
    path: FilePath,
    fd: Int,
) : NodeReadScope(path, fd),
    WriteScope {
    override suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount> =
        use {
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
        }

    override suspend fun truncate(to: ByteCount): Outcome<Unit> =
        use { call(path) { cb -> fs.ftruncate(fd, to.inWholeBytes.toDouble(), cb) }.fold({ Outcome.Ok }, { Outcome.failed(it) }) }

    override suspend fun sync(durability: Durability): Outcome<Unit> = syncNow(durability)
}

private class NodeAppendScope(
    path: FilePath,
    fd: Int,
) : NodeHandle(path, fd),
    AppendScope {
    override suspend fun append(
        from: ReadBuffer,
        durability: Durability,
    ): Outcome<FilePosition> =
        use {
            val total = from.remaining()
            var done = 0
            while (done < total) {
                val view = from.asUint8Array(from.position() + done, total - done)
                // O_APPEND: the position is ignored, each write lands at the end.
                val n =
                    call(path, done.bytes) { cb -> fs.write(fd, view, 0, total - done, null, cb) }
                        .fold({ r -> r as Int }, { why ->
                            from.position(from.position() + done)
                            return@use Outcome.failed(why)
                        })
                done += n
            }
            from.position(from.position() + done)
            val size = call(path) { cb -> fs.fstat(fd, cb) }.fold({ (it.size as Number).toLong() }, { return@use Outcome.failed(it) })
            syncNow(durability).fold({ Outcome.ok(FilePosition.endOf(size.bytes).backBy(done.bytes)) }, { Outcome.failed(it) })
        }

    override suspend fun sync(durability: Durability): Outcome<Unit> = syncNow(durability)

    override suspend fun close() = closeHandle()
}

private val system: FileSystem by lazy { FileSystem(if (isNode()) NodeFileEngine() else UnsupportedFileEngine) }

@ExperimentalIoApi
actual val FileSystem.Companion.System: FileSystem get() = system
