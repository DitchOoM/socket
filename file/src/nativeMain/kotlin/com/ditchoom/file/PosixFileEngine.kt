@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.file.native.ditchoom_file_access_list
import com.ditchoom.file.native.ditchoom_file_no_size_signal
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import platform.posix.EACCES
import platform.posix.EDQUOT
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EISDIR
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.ENOENT
import platform.posix.ENOSPC
import platform.posix.ENOTDIR
import platform.posix.ENOTEMPTY
import platform.posix.EPERM
import platform.posix.EROFS
import platform.posix.EXDEV
import platform.posix.O_APPEND
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.O_WRONLY
import platform.posix.SEEK_END
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.closedir
import platform.posix.errno
import platform.posix.fchmod
import platform.posix.fchown
import platform.posix.fstat
import platform.posix.ftruncate
import platform.posix.lseek
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.pread
import platform.posix.pwrite
import platform.posix.readdir
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.set_posix_errno
import platform.posix.stat
import platform.posix.unlink
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The Apple and Linux engine: `pread`/`pwrite` and the POSIX path calls on a [FileLane] (a bounded set of threads), never on
 * the caller's thread or an event loop, so far as they may wait. Failures are read from `errno` directly, so each one is the number the kernel gave
 * (XNU `bsd/sys/errno.h` and Linux `include/uapi/asm-generic/errno*.h`); a number no case names is [FileFailure.Os] with it.
 *
 * Linux reads what the page cache holds where it is asked for, and the rest on the ring of the process's sockets when there is one.
 * On Apple the lane's threads are a dispatch queue's, and the call is still the plain one: a `dispatch_io` channel is slower for every
 * read from the page cache and brings memory of its own to copy out of (measured, `docs/perf-log.md`).
 */
@ExperimentalIoApi
internal class PosixFileEngine(
    private val lane: FileLane,
    private val memory: BufferFactory = BufferPool.io,
    private val readsFor: ReadsFor = ReadsFor.Platform,
) : FileEngine {
    init {
        ditchoom_file_no_size_signal()
    }

    override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> =
        lane
            .make({ val _ = it.close() }) {
                openFd(
                    path,
                    O_RDONLY,
                ).fold({ Outcome.ok(PosixReadScope(path, it, lane, memory, readsFor) as ReadScope) }, { Outcome.failed(it) })
            }.asFileNotOpened()

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope, FileNotOpened> =
        lane
            .make({ val _ = it.close() }) {
                openFd(
                    path,
                    O_RDWR or create.flags(),
                ).fold({ Outcome.ok(PosixWriteScope(path, it, lane, memory, readsFor) as WriteScope) }, { Outcome.failed(it) })
            }.asFileNotOpened()

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, FileNotOpened> =
        lane
            .make({ val _ = it.close() }) {
                // The new file of a replace has the old file's access from its creation (see FileSystem.replace): made with its
                // owner's and others' bits, then given its owner and group, then the group's bits, so it is never wider.
                val old = keptAccess(of).fold({ it }, { return@make Outcome.failed(it) })
                when (old) {
                    is OldFile.Absent -> openFd(path, O_RDWR or O_CREAT or O_EXCL)
                    is OldFile.Kept -> openFd(path, O_RDWR or O_CREAT or O_EXCL, old.permissions.mode and OWNER_BITS)
                }.fold({ fd ->
                    if (old is OldFile.Kept) {
                        keepAccess(fd, old.permissions, of).fold({ }, { why ->
                            close(fd)
                            unlink(path.text)
                            return@make Outcome.failed(why)
                        })
                    }
                    Outcome.ok(PosixWriteScope(path, fd, lane, memory, readsFor) as WriteScope)
                }, { Outcome.failed(it) })
            }.asFileNotOpened()

    /** The bits, owner and group of the file [old] leads to, to give its replacement; none when it is no plain file or not there. */
    private fun keptAccess(old: FilePath): Outcome<OldFile<Access>, Failure> =
        memScoped {
            val st = alloc<stat>()
            if (platform.posix.stat(old.text, st.ptr) != 0) {
                val e = errno
                return@memScoped if (e == ENOENT) Outcome.ok(OldFile.Absent) else Outcome.failed(failureOf(e, old))
            }
            if ((st.st_mode.toInt() and S_IFMT.toInt()) != S_IFREG.toInt()) return@memScoped Outcome.ok(OldFile.Absent)
            Outcome.ok(OldFile.Kept(Access(st.st_mode.toInt() and PERMISSION_BITS, st.st_uid, st.st_gid)))
        }

    /**
     * Gives the open new file [fd] the owner, group and bits of [old], asking for a change only where the file differs and
     * judging the answer by what the file has afterwards, so a volume that keeps no real owners or bits (vfat, SMB, shared
     * storage) works as long as the file is not wider than the old one was: an owner that cannot be kept, or bits wider than
     * asked, are [FileFailure.AccessDenied]; a group that cannot be kept leaves the group's bits out.
     */
    private fun keepAccess(
        fd: Int,
        old: Access,
        at: FilePath,
    ): Outcome<Unit, Failure> {
        var now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        if (now.uid != old.uid) {
            fchown(fd, old.uid, old.gid)
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
            if (now.uid != old.uid) return Outcome.failed(FileFailure.AccessDenied(at))
        } else if (now.gid != old.gid) {
            fchown(fd, UInt.MAX_VALUE, old.gid)
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        }
        val groupKept = now.gid == old.gid
        // An access list names more than the nine bits do: it is copied (with the group kept, whose entry it holds) or the replace is refused,
        // never dropped, since the new file would be open to people the old one shut out.
        val list = ditchoom_file_access_list(at.text, if (groupKept) fd else -1)
        if (list < 0 || (list == 1 && !groupKept)) return Outcome.failed(FileFailure.AccessDenied(at))
        if (list == 1) now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        val want = if (groupKept) old.mode else bitsWithoutGroup(old.mode)
        if (now.mode != want) {
            fchmod(fd, want.convert())
            now = accessOf(fd, at).fold({ it }, { return Outcome.failed(it) })
        }
        // Narrower is fine, wider than the old file gave is not, whether the system refused or only did nothing.
        if (now.mode and want.inv() != 0) return Outcome.failed(FileFailure.AccessDenied(at))
        return Outcome.Ok
    }

    private fun accessOf(
        fd: Int,
        at: FilePath,
    ): Outcome<Access, Failure> =
        memScoped {
            val st = alloc<stat>()
            if (fstat(fd, st.ptr) != 0) {
                Outcome.failed(failureOf(errno, at))
            } else {
                Outcome.ok(Access(st.st_mode.toInt() and PERMISSION_BITS, st.st_uid, st.st_gid))
            }
        }

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope, FileNotOpened> =
        lane
            .make({ val _ = it.close() }) {
                openFd(path, O_WRONLY or O_APPEND or create.flags()).fold({
                    Outcome.ok(PosixAppendScope(path, it, lane) as AppendScope)
                }, { Outcome.failed(it) })
            }.asFileNotOpened()

    private fun Create.flags(): Int =
        when (this) {
            Create.IfMissing -> O_CREAT
            Create.New -> O_CREAT or O_EXCL
            Create.Existing -> 0
        }

    private fun openFd(
        path: FilePath,
        flags: Int,
        mode: Int = DEFAULT_MODE,
    ): Outcome<Int, Failure> {
        val fd = uninterrupted { open(path.text, flags or O_CLOEXEC, mode) }
        if (fd < 0) return Outcome.failed(failureOf(errno, path))
        // open(2) on a directory succeeds for O_RDONLY, so the kind is read from the descriptor.
        val kind = kindOfFd(fd)
        if (kind == FileKind.Directory) {
            close(fd)
            return Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
        }
        return Outcome.ok(fd)
    }

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead> =
        lane
            .run {
                memScoped {
                    val st = alloc<stat>()
                    if (uninterrupted { platform.posix.stat(path.text, st.ptr) } !=
                        0
                    ) {
                        return@memScoped Outcome.failed(failureOf(errno, path))
                    }
                    Outcome.ok(FileMetadata(st.st_size.bytes, kindOf(st.st_mode.toInt()), modified(st)))
                }
            }.asPathNotRead()

    override suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged> =
        lane
            .run {
                var prefix = if (path.isAbsolute) "" else null
                for (segment in path.segments) {
                    prefix = if (prefix == null) segment else "$prefix/$segment"
                    val here = if (path.isAbsolute) prefix else prefix
                    if (uninterrupted { mkdir(here, 493u.convert()) } != 0) {
                        val e = errno
                        if (e == EEXIST) {
                            if (kindOfPath(here, follow = true) !=
                                FileKind.Directory
                            ) {
                                return@run Outcome.failed(FileFailure.WrongKind(path, FileKind.File))
                            }
                        } else {
                            return@run Outcome.failed(failureOf(e, path))
                        }
                    }
                }
                Outcome.Ok
            }.asPathNotChanged()

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, PathNotChanged> = lane.run { removed(path, missing) }.asPathNotChanged()

    override suspend fun discardReplacement(path: FilePath): Outcome<Unit, PathNotChanged> =
        lane
            .always {
                removed(path, Missing.Ignore)
            }.asPathNotChanged()

    private fun removed(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, Failure> {
        val isDir = kindOfPath(path.text) == FileKind.Directory
        val rc = uninterrupted { if (isDir) rmdir(path.text) else unlink(path.text) }
        if (rc == 0) return Outcome.Ok
        val e = errno
        return if (e == ENOENT && missing == Missing.Ignore) Outcome.Ok else Outcome.failed(failureOf(e, path))
    }

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> = lane.run { renamed(from, to) }.asPathNotChanged()

    override suspend fun moveReplacement(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> = lane.always { renamed(from, to) }.asPathNotChanged()

    private fun renamed(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, Failure> {
        if (uninterrupted { rename(from.text, to.text) } == 0) return Outcome.Ok
        val e = errno
        return Outcome.failed(if (e == EXDEV) FileFailure.CrossDevice(from, to) else failureOf(e, from).ofMoveTo(to))
    }

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, PathNotRead> =
        lane
            .run {
                var d = opendir(dir.text)
                while (d == null && errno == EINTR) d = opendir(dir.text)
                if (d == null) return@run Outcome.failed(failureOf(errno, dir))
                try {
                    while (true) {
                        // Null is the end or an error, and only errno tells which.
                        set_posix_errno(0)
                        val entry = readdir(d) ?: break
                        val name = entry.pointed.d_name.toKString()
                        if (name == "." || name == "..") continue
                        val child = FilePath.of(if (dir.text.endsWith("/")) dir.text + name else dir.text + "/" + name)
                        val path = child.fold({ it }, { return@run Outcome.failed(it) })
                        val kind = kindOfPath(path.text)
                        // Deleted since the directory named it: it is not there any more, so it is left out.
                        if (kind == FileKind.Other && isGone(path.text)) continue
                        block(path, kind)
                    }
                    val failed = errno
                    if (failed != 0) Outcome.failed(failureOf(failed, dir)) else Outcome.Ok
                } finally {
                    closedir(d)
                }
            }.asPathNotRead()

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, DirectoryNotSynced> {
        if (durability == Durability.InSystem) return Outcome.ok(durability)
        return lane
            .run {
                val fd = uninterrupted { open(dir.text, O_RDONLY or O_DIRECTORY or O_CLOEXEC) }
                if (fd < 0) return@run Outcome.failed(failureOf(errno, dir))
                val synced = syncDirectoryDescriptor(fd, durability, dir)
                close(fd)
                synced.fold({ Outcome.ok(it) }, { Outcome.failed(FileFailure.SyncFailed(it)) })
            }.asDirectoryNotSynced()
    }

    override fun withBufferFactory(factory: BufferFactory): FileEngine = PosixFileEngine(lane, factory, readsFor)

    override suspend fun lock(path: FilePath): Outcome<FileLock, FileNotOpened> =
        lane
            .make({
                it.release()
            }) { posixLock(path, lane) }
            .asFileNotOpened()
}

/** 0644, the mode a new file is made with. */
private const val DEFAULT_MODE: Int = 420

/** Read, write and execute of owner, group and others (0777); setuid, setgid and sticky are not carried to new content. */
private const val PERMISSION_BITS: Int = 511

/** The mode, owner and group of the file a replace replaces. */
private class Access(
    val mode: Int,
    val uid: UInt,
    val gid: UInt,
)

/** Runs [call], which answers -1 with `errno` when it fails, again for as long as a signal interrupts it; its last answer. */
internal inline fun uninterrupted(call: () -> Int): Int {
    while (true) {
        val answer = call()
        if (answer != -1 || errno != EINTR) return answer
    }
}

/** As [uninterrupted]: 0, or the error. */
internal inline fun untilUninterrupted(call: () -> Int): Int = if (uninterrupted(call) >= 0) 0 else errno

private fun kindOf(mode: Int): FileKind =
    when (mode and S_IFMT.toInt()) {
        S_IFREG.toInt() -> FileKind.File
        S_IFDIR.toInt() -> FileKind.Directory
        else -> FileKind.Other
    }

private fun kindOfFd(fd: Int): FileKind =
    memScoped {
        val st = alloc<stat>()
        if (uninterrupted { fstat(fd, st.ptr) } != 0) FileKind.Other else kindOf(st.st_mode.toInt())
    }

/** Whether nothing is at [path], a link included. */
private fun isGone(path: String): Boolean = memScoped { uninterrupted { lstat(path, alloc<stat>().ptr) } != 0 && errno == ENOENT }

/** What [path] is; a symbolic link is what it points at when [follow], and [FileKind.Other] when not. */
internal fun kindOfPath(
    path: String,
    follow: Boolean = false,
): FileKind =
    memScoped {
        val st = alloc<stat>()
        val rc = uninterrupted { if (follow) platform.posix.stat(path, st.ptr) else lstat(path, st.ptr) }
        if (rc != 0) FileKind.Other else kindOf(st.st_mode.toInt())
    }

internal fun failureOf(
    code: Int,
    at: FilePath,
    written: ByteCount = ByteCount.ZERO,
): Failure =
    when (code) {
        ENOENT -> FileFailure.NotFound(at)
        EEXIST -> FileFailure.AlreadyExists(at)
        EACCES, EPERM -> FileFailure.AccessDenied(at)
        EISDIR -> FileFailure.WrongKind(at, FileKind.Directory)
        ENOTDIR -> FileFailure.WrongKind(at, FileKind.File)
        ENOTEMPTY -> FileFailure.NotEmpty(at)
        EROFS -> FileFailure.ReadOnlyVolume
        ENOSPC, EDQUOT -> FileFailure.NoSpace(written)
        EMFILE -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.Process))
        ENFILE -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.System))
        else -> FileFailure.Os(OsCode(code))
    }

/** An open descriptor that is closed once no call is using it: a close while a `pread` runs would let the number be reused. */
internal open class PosixHandle(
    val path: FilePath,
    private val fd: Int,
    val lane: FileLane,
) {
    private val uses = Uses()

    /** Runs [op] with the descriptor, or answers [FileFailure.Closed] when the handle is closing. */
    inline fun <T> use(op: (Int) -> Outcome<T, Failure>): Outcome<T, Failure> {
        if (!uses.enter()) return Outcome.failed(FileFailure.Closed)
        try {
            return op(fd)
        } finally {
            // On the lane if it has a place, since a close may wait; there is nobody left to tell how it went.
            if (uses.leave() && !lane.launch { close(fd) }) close(fd)
        }
    }

    /** What the system said to the close, when no call was under way: with one, the descriptor goes when the last of them returns. */
    suspend fun closeHandle(): Outcome<Unit, FileNotClosed> =
        if (uses.close() == Uses.Close.Now) lane.always { closeNow() }.asFileNotClosed() else Outcome.Ok

    /** Never a second time: a close that failed has let the number go, and a signal does not keep it from that (`close(2)`). */
    private fun closeNow(): Outcome<Unit, Failure> {
        if (close(fd) == 0) return Outcome.Ok
        val e = errno
        return if (e == EINTR) Outcome.Ok else Outcome.failed(failureOf(e, path))
    }

    protected val syncs = SyncRecord()

    /** This file's calls that must come one after another: its appends and its syncs. */
    protected val inOrder: FileLane = lane.oneAtATime()

    protected fun syncNow(durability: Durability): Outcome<Durability, Failure> =
        use { fd ->
            syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
            if (durability ==
                Durability.InSystem
            ) {
                Outcome.ok(durability)
            } else {
                syncs.settle(durability, syncDescriptor(fd, durability, path))
            }
        }
}

/** The platform's reads of the file [handle] has open. */
internal expect fun readsOf(handle: PosixHandle): Reads

/** How an engine makes the reads of each file it opens: the platform's, or the ones a test hands it. */
internal fun interface ReadsFor {
    fun of(handle: PosixHandle): Reads

    companion object {
        val Platform = ReadsFor(::readsOf)
    }
}

/** Each read is one `pread` on the lane. */
internal class LaneReads(
    private val handle: PosixHandle,
) : Reads {
    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead> =
        handle.lane
            .run {
                handle.use { fd ->
                    answerOf(
                        into,
                    ) { address, room ->
                        pread(
                            fd,
                            address.toCPointer<ByteVar>(),
                            room.convert(),
                            at.fromStart,
                        ).toLong().orErrno()
                    }.toReadAt(handle.path)
                }
            }.asFileNotRead()
}

/** What a call answered, or the negative `errno` it failed with. */
internal fun Long.orErrno(): Long = if (this < 0) -errno.toLong() else this

/** Runs [call] with the address and the size of the room [into] has left, again when a signal interrupts it, and moves the position past what it read; its answer. */
internal inline fun answerOf(
    into: WriteBuffer,
    call: (address: Long, room: Int) -> Long,
): Long {
    var got: Long
    do {
        got = (into as ReadBuffer).withNativeAddress { address, room -> call(address, room) }
    } while (got == -EINTR.toLong())
    if (got > 0) into.position(into.position() + got.toInt())
    return got
}

/** The answer of a read of the file at [path]: a count, 0 at the end, or the negative `errno`. */
internal fun Long.toReadAt(path: FilePath): Outcome<ReadAt, Failure> =
    when {
        this < 0 -> Outcome.failed(failureOf(-toInt(), path))
        this == 0L -> Outcome.ok(ReadAt.End)
        else -> Outcome.ok(ReadAt.got(toInt()))
    }

private open class PosixReadScope(
    path: FilePath,
    fd: Int,
    lane: FileLane,
    final override val bufferFactory: BufferFactory,
    readsFor: ReadsFor,
) : PosixHandle(path, fd, lane),
    ReadScope {
    override suspend fun size(): Outcome<ByteCount, FileNotRead> =
        lane
            .run {
                use { fd ->
                    memScoped {
                        val st = alloc<stat>()
                        if (uninterrupted { fstat(fd, st.ptr) } !=
                            0
                        ) {
                            Outcome.failed(failureOf(errno, path))
                        } else {
                            Outcome.ok(st.st_size.bytes)
                        }
                    }
                }
            }.asFileNotRead()

    private val reads = readsFor.of(this)

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead> =
        if (into.hasRemaining()) intoMemory(into, bufferFactory) { reads.read(at, it) } else Outcome.ok(ReadAt.NoRoom).asFileNotRead()

    override suspend fun close(): Outcome<Unit, FileNotClosed> = closeHandle()
}

private class PosixWriteScope(
    path: FilePath,
    fd: Int,
    lane: FileLane,
    memory: BufferFactory,
    readsFor: ReadsFor,
) : PosixReadScope(path, fd, lane, memory, readsFor),
    WriteScope {
    override suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount, FileNotWritten> =
        lane
            .run {
                use { fd ->
                    syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
                    val total = from.remaining()
                    var done = 0
                    var failed = 0
                    from.withNativeAddress { address, _ ->
                        val base = address.toCPointer<ByteVar>()!!
                        while (done < total) {
                            val n = pwrite(fd, base + done, (total - done).convert(), at.fromStart + done).toInt()
                            if (n < 0) {
                                if (errno == EINTR) continue
                                failed = errno
                                break
                            }
                            done += n
                        }
                    }
                    from.position(from.position() + done)
                    if (failed != 0) Outcome.failed(failureOf(failed, path, done.bytes)) else Outcome.ok(done.bytes)
                }
            }.asFileNotWritten()

    override suspend fun truncate(to: ByteCount): Outcome<Unit, FileNotWritten> =
        lane
            .run {
                use { fd ->
                    syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
                    if (uninterrupted { ftruncate(fd, to.inWholeBytes) } != 0) Outcome.failed(failureOf(errno, path)) else Outcome.Ok
                }
            }.asFileNotWritten()

    override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
        inOrder
            .run {
                syncNow(durability)
            }.asFileNotSynced()
}

private class PosixAppendScope(
    path: FilePath,
    fd: Int,
    lane: FileLane,
) : PosixHandle(path, fd, lane),
    AppendScope {
    override suspend fun append(
        from: ReadBuffer,
        durability: Durability,
    ): Outcome<FilePosition, FileNotAppended> =
        inOrder
            .run {
                use { fd ->
                    syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
                    val total = from.remaining()
                    var landed = FilePosition.Start
                    var done = 0
                    var failed = 0
                    from.withNativeAddress { address, _ ->
                        val base = address.toCPointer<ByteVar>()!!
                        while (done < total) {
                            // write(2), not pwrite: Apple's pwrite on an O_APPEND descriptor writes at the offset it is given.
                            val n = platform.posix.write(fd, base + done, (total - done).convert()).toInt()
                            if (n < 0) {
                                if (errno == EINTR) continue
                                failed = errno
                                break
                            }
                            if (done == 0) landed = lastWriteBegan(fd, n.toLong())
                            done += n
                        }
                    }
                    from.position(from.position() + done)
                    if (failed != 0) return@use Outcome.failed(appendFailure(landed, done.bytes, failureOf(failed, path, done.bytes)))
                    if (total == 0) landed = FilePosition.endOf(lseek(fd, 0, SEEK_END).coerceAtLeast(0L).bytes)
                    synced(landed, done.bytes, durability)
                }
            }.asFileNotAppended()

    override suspend fun append(
        from: List<ReadBuffer>,
        durability: Durability,
    ): Outcome<FilePosition, FileNotAppended> =
        inOrder
            .run {
                use { fd ->
                    syncs.soFar().fold({ }, { return@use Outcome.failed(it) })
                    val written = gatherAll(fd, from)
                    if (written.failed != 0) {
                        return@use Outcome.failed(
                            appendFailure(written.landed, written.bytes, failureOf(written.failed, path, written.bytes)),
                        )
                    }
                    synced(written.landed, written.bytes, durability)
                }
            }.asFileNotAppended()

    /** Syncs the [stored] bytes that were written and answers [landed], where they began. */
    private fun synced(
        landed: FilePosition,
        stored: ByteCount,
        durability: Durability,
    ): Outcome<FilePosition, Failure> =
        syncNow(durability).fold({ Outcome.ok(landed) }, { Outcome.failed(appendFailure(landed, stored, it)) })

    override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
        inOrder
            .run {
                syncNow(durability)
            }.asFileNotSynced()

    override suspend fun close(): Outcome<Unit, FileNotClosed> = closeHandle()
}

/**
 * The lane of the process's [FileSystem.System]: up to 32 threads, 256 calls. Its calls wait for the drive and not for a core, and a drive
 * works on many at once; the threads are there only while so many calls are.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun newPosixLane(): FileLane = FileLane(blockingThreads.limitedParallelism(32), capacity = 256)

/** Threads that may wait for a disk: the platform's cheapest way to one and back. */
internal expect val blockingThreads: CoroutineDispatcher
