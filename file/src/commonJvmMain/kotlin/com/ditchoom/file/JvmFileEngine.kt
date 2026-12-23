@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryStream
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Instant

private fun PosixFilePermission.isGroup(): Boolean = name.startsWith("GROUP")

/** The permissions (rwx only), owner and group of the file a replace replaces. */
private class Access(
    val permissions: Set<PosixFilePermission>,
    val owner: UserPrincipal,
    val group: GroupPrincipal,
)

/**
 * The JVM and Android engine: `FileChannel` positioned calls on a [FileLane] of platform threads (never virtual threads, never
 * `Dispatchers.IO`, which is unbounded and shared with the program). Every blocking call, `open` and `stat` included, runs on
 * the lane.
 *
 * Failures come from the JDK's exception types; the JDK gives no errno, so the few that arrive only as a
 * [FileSystemException] reason are read from the reason text `strerror` gives (OpenJDK `UnixException.translateToIOException`
 * builds it from `strerror(errno)`; on Windows from the system message). A reason no case knows is [FileFailure.PlatformSaid] with
 * the JDK's text.
 */
@ExperimentalIoApi
internal class JvmFileEngine(
    private val lane: FileLane,
    private val memory: BufferFactory = BufferPool.io,
) : FileEngine {
    private fun path(p: FilePath): Path = Paths.get(p.text)

    override suspend fun openRead(path: FilePath): Outcome<ReadScope> =
        lane.make({ it.close() }) {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                Outcome.ok(JvmReadScope(path, FileChannel.open(p, StandardOpenOption.READ), lane, memory) as ReadScope)
            }
        }

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope> =
        lane.make({ it.close() }) {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                Outcome.ok(
                    JvmWriteScope(
                        path,
                        FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE, *create.options()),
                        lane,
                        memory,
                    ) as WriteScope,
                )
            }
        }

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope> =
        lane.make({ it.close() }) {
            guard(path) {
                val p = path(path)
                val old = keptAccess(of).fold({ it }, { return@guard Outcome.failed(it) })
                when (old) {
                    is OldFile.Absent ->
                        Outcome.ok(
                            JvmWriteScope(
                                path,
                                FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE, *Create.New.options()),
                                lane,
                                memory,
                            ) as WriteScope,
                        )
                    is OldFile.Kept -> createdLike(path, p, of, old.permissions)
                }
            }
        }

    /**
     * Creates the new file of a replace with the old file's access (see FileSystem.replace): made with its owner's and others'
     * bits (the creation's umask can only narrow them), then given its owner and group, then the exact bits, so it is never
     * wider. The owner it cannot keep is [FileFailure.AccessDenied]; a group it cannot keep leaves the group's bits out.
     */
    private fun createdLike(
        target: FilePath,
        p: Path,
        old: FilePath,
        access: Access,
    ): Outcome<WriteScope> {
        val channel =
            FileChannel.open(
                p,
                setOf(StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                PosixFilePermissions.asFileAttribute(access.permissions.filterNot { it.isGroup() }.toSet()),
            )
        try {
            val view = Files.getFileAttributeView(p, PosixFileAttributeView::class.java)
            // Ask for a change only where the file differs, and judge the answer by what the file has afterwards, so a volume
            // that keeps no real owners or bits (vfat, SMB, shared storage) works as long as the file is not wider than the old
            // one was: an owner that cannot be kept, or bits wider than asked, are AccessDenied; a group that cannot be kept
            // leaves the group's bits out.
            var now = view.readAttributes()
            if (now.owner() != access.owner) {
                try {
                    view.setOwner(access.owner)
                } catch (e: IOException) {
                    // judged below
                }
                now = view.readAttributes()
                if (now.owner() != access.owner) throw java.nio.file.AccessDeniedException(old.text)
            }
            if (now.group() != access.group) {
                try {
                    view.setGroup(access.group)
                } catch (e: IOException) {
                    // judged below
                }
                now = view.readAttributes()
            }
            val want = if (now.group() == access.group) access.permissions else access.permissions.filterNot { it.isGroup() }.toSet()
            if (now.permissions() != want) {
                try {
                    view.setPermissions(want)
                } catch (e: IOException) {
                    // judged below
                }
                now = view.readAttributes()
            }
            if (!want.containsAll(now.permissions())) throw java.nio.file.AccessDeniedException(old.text)
        } catch (e: Exception) {
            channel.close()
            Files.deleteIfExists(p)
            return Outcome.failed(e.toFailure(target))
        }
        return Outcome.ok(JvmWriteScope(target, channel, lane, memory) as WriteScope)
    }

    /**
     * The bits (rwx only), owner and group of the file [old] leads to, to give its replacement; none when this file store has no
     * POSIX permissions (Windows), there is no such file (or only a dangling link), or it is no plain file.
     */
    private fun keptAccess(old: FilePath): Outcome<OldFile<Access>> {
        val p = path(old)
        if (!p.fileSystem.supportedFileAttributeViews().contains("posix")) return Outcome.ok(OldFile.Absent)
        val attributes =
            try {
                Files.readAttributes(p, PosixFileAttributes::class.java)
            } catch (e: NoSuchFileException) {
                return Outcome.ok(OldFile.Absent)
            }
        return if (attributes.isRegularFile) {
            Outcome.ok(OldFile.Kept(Access(attributes.permissions(), attributes.owner(), attributes.group())))
        } else {
            Outcome.ok(OldFile.Absent)
        }
    }

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope> =
        lane.make({ it.close() }) {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                // This open makes the file as it was asked to, and its failures are typed; the one kept is the stream's, whose cursor
                // can be read. Both must have opened the same file: a file taken away in between is one that is not there.
                FileChannel.open(p, StandardOpenOption.WRITE, *create.options()).use {
                    val made = keyOf(p)
                    val stream = FileOutputStream(p.toFile(), true)
                    try {
                        if (keyOf(p) == made) {
                            return@guard Outcome.ok(JvmAppendScope(path, stream.channel, lane, StreamCursor(stream), memory) as AppendScope)
                        }
                    } catch (e: IOException) {
                        stream.close()
                        throw e
                    }
                    stream.close()
                    Outcome.failed(FileFailure.NotFound(path))
                }
            }
        }

    /** What tells the file at [at] from any other, where the system has such a thing. */
    private fun keyOf(at: Path): String = "${Files.readAttributes(at, BasicFileAttributes::class.java).fileKey()}"

    private fun Create.options(): Array<StandardOpenOption> =
        when (this) {
            Create.IfMissing -> arrayOf(StandardOpenOption.CREATE)
            Create.New -> arrayOf(StandardOpenOption.CREATE_NEW)
            Create.Existing -> emptyArray()
        }

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata> =
        lane.run {
            guard(path) {
                val a = Files.readAttributes(path(path), BasicFileAttributes::class.java)
                val kind =
                    when {
                        a.isRegularFile -> FileKind.File
                        a.isDirectory -> FileKind.Directory
                        else -> FileKind.Other
                    }
                val modified = a.lastModifiedTime().toInstant()
                Outcome.ok(FileMetadata(a.size().bytes, kind, Instant.fromEpochSeconds(modified.epochSecond, modified.nano)))
            }
        }

    override suspend fun createDirectories(path: FilePath): Outcome<Unit> =
        lane.run {
            guard(path) {
                val p = path(path)
                if (Files.exists(p) && !Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.File))
                Files.createDirectories(p)
                Outcome.Ok
            }
        }

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit> =
        lane.run {
            guard(path) {
                val gone = Files.deleteIfExists(path(path))
                if (!gone && missing == Missing.Fail) Outcome.failed(FileFailure.NotFound(path)) else Outcome.Ok
            }
        }

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit> =
        lane.run {
            try {
                Files.move(path(from), path(to), StandardCopyOption.ATOMIC_MOVE)
                Outcome.Ok
            } catch (_: AtomicMoveNotSupportedException) {
                Outcome.failed(FileFailure.CrossDevice(from, to))
            } catch (e: Exception) {
                Outcome.failed(e.toFailure(from).ofMoveTo(to))
            }
        }

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit> =
        lane.run {
            guard(dir) { listing(dir) }.fold({ listing -> listing.use { each(it, dir, block) } }, { Outcome.failed(it) })
        }

    private fun each(
        listing: DirectoryStream<Path>,
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit> {
        val entries = listing.iterator()
        while (true) {
            when (val next = nextOf(entries, dir)) {
                Listed.End -> return Outcome.Ok
                Listed.Gone -> continue
                // Outside of every catch here: what the caller's own block throws is the caller's.
                is Listed.Entry -> block(next.path, next.kind)
                is Listed.Failed -> return Outcome.failed(next.why)
            }
        }
    }

    /** One step of a listing. */
    private sealed interface Listed {
        object End : Listed

        /** Deleted since the directory named it: it is not there any more, so it is left out. */
        object Gone : Listed

        class Entry(
            val path: FilePath,
            val kind: FileKind,
        ) : Listed

        class Failed(
            val why: Failure,
        ) : Listed
    }

    private fun listing(dir: FilePath): Outcome<DirectoryStream<Path>> {
        val base = path(dir)
        if (Files.exists(base) && !Files.isDirectory(base)) return Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
        return Outcome.ok(Files.newDirectoryStream(base))
    }

    private fun nextOf(
        entries: Iterator<Path>,
        dir: FilePath,
    ): Listed =
        try {
            entryOf(entries, dir)
        } catch (e: Exception) {
            Listed.Failed(e.toFailure(dir))
        }

    private fun entryOf(
        entries: Iterator<Path>,
        dir: FilePath,
    ): Listed {
        if (!entries.hasNext()) return Listed.End
        val entry = entries.next()
        val a =
            try {
                Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return Listed.Gone
            }
        val kind =
            when {
                a.isRegularFile -> FileKind.File
                a.isDirectory -> FileKind.Directory
                else -> FileKind.Other
            }
        // Joined with the contract's separator, whatever the platform's own is (Windows lists `\`).
        val child = FilePath.of(if (dir.text.endsWith("/")) dir.text + entry.fileName else dir.text + "/" + entry.fileName)
        return child.fold({ Listed.Entry(it, kind) }, { Listed.Failed(it) })
    }

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability> {
        if (durability == Durability.None) return Outcome.ok(durability)
        return lane.run {
            guard(dir) {
                val p = path(dir)
                if (Files.exists(p) && !Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
                // Windows opens no directory as a file, and has no other call that syncs one.
                if (File.separatorChar == '\\') return@guard Outcome.failed(FileFailure.Unsupported(FileFeature.DirectorySync))
                FileChannel.open(p, StandardOpenOption.READ).use { channel ->
                    try {
                        // Always with the metadata: a directory is nothing else, and fdatasync may leave it out.
                        channel.force(true)
                        Outcome.ok(volumeKeeps(p))
                    } catch (e: IOException) {
                        Outcome.failed(FileFailure.SyncFailed(e.toFailure(dir)))
                    }
                }
            }
        }
    }

    private val locks = JvmLocks(lane.oneAtATime())

    override suspend fun lock(path: FilePath): Outcome<LockAnswer> = locks.lock(path)
}

/**
 * What `FileChannel.force` reaches at [path] when it does not throw. On a Mac the JDK falls back to a plain `fsync` where the volume
 * refuses `F_FULLFSYNC`, and does not say so (`FileDispatcherImpl.c`): only a volume whose kind is known to take it counts.
 */
private fun volumeKeeps(path: Path): Durability {
    if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return Durability.Flushed
    val kind =
        try {
            Files.getFileStore(path).type()
        } catch (_: IOException) {
            // Nothing is at the path any more: the file is still open and its volume is not known.
            return Durability.None
        }
    return if (kind in FLUSHING_VOLUMES) Durability.Flushed else Durability.None
}

/** The local file systems of a Mac. */
private val FLUSHING_VOLUMES = setOf("apfs", "hfs", "exfat", "msdos")

private fun WriteBuffer.jvmBytes(): ByteBuffer = ((this as ReadBuffer).unwrapFully() as BaseJvmBuffer).byteBuffer

private fun ReadBuffer.jvmBytes(): ByteBuffer = (unwrapFully() as BaseJvmBuffer).byteBuffer

internal open class JvmHandle(
    val path: FilePath,
    val channel: FileChannel,
    val lane: FileLane,
) {
    private val closed = AtomicBoolean(false)

    fun <T> openOr(op: () -> Outcome<T>): Outcome<T> =
        if (closed.get()) {
            Outcome.failed(FileFailure.Closed)
        } else {
            try {
                op()
            } catch (e: Exception) {
                Outcome.failed(e.toFailure(path))
            }
        }

    /** Called once, as the handle closes, before the descriptor is released. */
    protected open fun closing() {}

    suspend fun close(): Outcome<Unit> {
        if (!closed.compareAndSet(false, true)) return Outcome.Ok
        closing()
        // On the lane's threads, since a network volume or shared storage takes what was written now. A read in flight answers Closed.
        return lane.always {
            try {
                channel.close()
                Outcome.Ok
            } catch (e: IOException) {
                // The descriptor is released either way.
                Outcome.failed(e.toFailure(path))
            }
        }
    }

    protected val syncs = SyncRecord()

    /** This file's calls that must come one after another: its appends and its syncs. */
    protected val inOrder: FileLane = lane.oneAtATime()

    /** What a sync that did not fail reached on this file's volume; asked of it once. */
    private val reached: Durability by lazy(LazyThreadSafetyMode.PUBLICATION) { volumeKeeps(Paths.get(path.text)) }

    protected fun syncNow(durability: Durability): Outcome<Durability> =
        syncs.soFar().fold({
            val answer =
                openOr {
                    when (durability) {
                        Durability.None -> return@openOr Outcome.ok(durability)
                        // force(false) is fdatasync on Linux; on macOS both are F_FULLFSYNC, whatever the argument
                        // (OpenJDK FileDispatcherImpl.force0, read in the JDK 25 binary: fcntl 51).
                        Durability.Ordered -> channel.force(false)
                        Durability.Flushed -> channel.force(true)
                    }
                    Outcome.ok(reached)
                }
            syncs.settle(answer)
        }, { Outcome.failed(it) })
}

internal open class JvmReadScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
    protected val memory: BufferFactory,
) : JvmHandle(path, channel, lane),
    ReadScope {
    override suspend fun size(): Outcome<ByteCount> = lane.run { openOr { Outcome.ok(channel.size().bytes) } }

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt> =
        lane.run {
            openOr {
                val got = intoMemory(into, memory) { channel.read(it.jvmBytes(), at.fromStart) }
                Outcome.ok(if (got <= 0) ReadAt.End else ReadAt.got(got))
            }
        }

    // Read-ahead: after two reads in sequence the next chunk is read on the lane while the caller uses this one. The handle owns
    // at most that one chunk until the next read takes it; a failure in it belongs to the read that asks for it, and the
    // handle's close frees whatever is left. A lent read at a position (`read(at, length)`) never comes through here.
    private val ahead = AtomicReference<Ahead>(Ahead.None)

    /** Where a test steps in: before the read ahead reads (to hold it), and a failure for it to meet after its chunk is taken. */
    internal class AheadSeam {
        val before = AtomicReference<() -> Unit> { }
        val fault = AtomicReference<Any>(NoFault)
    }

    internal object NoFault

    internal val seam = AheadSeam()
    private val sequenceEnd = AtomicLong(-1)

    override suspend fun readChunk(
        at: FilePosition,
        want: Int,
        memory: BufferFactory,
    ): Outcome<PlatformBuffer> {
        val taken = ahead.getAndUpdate { if (it is Ahead.Closed) it else Ahead.None }
        val answer: Outcome<PlatformBuffer> =
            if (taken is Ahead.Pending && taken.at == at.fromStart) {
                val ready =
                    try {
                        taken.done.await()
                    } catch (e: CancellationException) {
                        // The caller stopped waiting: the chunk the read ahead brings is nobody's, so it is given back.
                        discard(taken)
                        throw e
                    }
                // An end read ahead may be stale (the file grew since): it is confirmed by a read of its own, once, at the end.
                if (reachedEnd(ready)) read(at.fromStart, want, memory) else ready
            } else {
                if (taken is Ahead.Pending) discard(taken)
                read(at.fromStart, want, memory)
            }
        return followUp(answer, at.fromStart, want, memory)
    }

    private suspend fun read(
        at: Long,
        want: Int,
        memory: BufferFactory,
    ): Outcome<PlatformBuffer> = lane.make({ it.freeIfNeeded() }) { openOr { fetch(at, want, memory) } }

    /** Notes where the stream stands after [answer]; after two reads in sequence that came back full, starts the next one ahead. */
    private fun followUp(
        answer: Outcome<PlatformBuffer>,
        at: Long,
        want: Int,
        memory: BufferFactory,
    ): Outcome<PlatformBuffer> {
        val buffer = answer.fold({ it }, { return Outcome.failed(it) })
        val got = buffer.remaining()
        val inSequence = at == sequenceEnd.get()
        sequenceEnd.set(at + got)
        if (inSequence && got == want) startAhead(at + got, want, memory)
        return answer
    }

    private fun reachedEnd(answer: Outcome<PlatformBuffer>): Boolean = answer.fold({ false }, { it === End.PeerFinished })

    private fun startAhead(
        at: Long,
        want: Int,
        memory: BufferFactory,
    ) {
        val done = CompletableDeferred<Outcome<PlatformBuffer>>()
        val pending = Ahead.Pending(at, done)
        if (!ahead.compareAndSet(Ahead.None, pending)) return
        if (!lane.launch {
                seam.before.get().invoke()
                done.complete(openOr { fetch(at, want, memory, ahead = true) })
            }
        ) {
            ahead.compareAndSet(pending, Ahead.None)
        }
    }

    private fun fetch(
        at: Long,
        want: Int,
        memory: BufferFactory,
        ahead: Boolean = false,
    ): Outcome<PlatformBuffer> {
        val chunk = memory.allocate(want.bytes)
        chunk.setLimit(want)
        try {
            if (ahead) {
                val fault = seam.fault.getAndSet(NoFault)
                if (fault is Failure) {
                    chunk.freeIfNeeded()
                    return Outcome.failed(fault)
                }
            }
            val got = intoMemory(chunk, this.memory) { channel.read(it.jvmBytes(), at) }
            if (got <= 0) {
                chunk.freeIfNeeded()
                return Outcome.failed(End.PeerFinished)
            }
            chunk.resetForRead()
            return Outcome.ok(chunk)
        } catch (e: Exception) {
            chunk.freeIfNeeded()
            return Outcome.failed(e.toFailure(path))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun discard(pending: Ahead.Pending) {
        pending.done.invokeOnCompletion { cause ->
            if (cause == null) pending.done.getCompleted().fold({ it.freeIfNeeded() }, { })
        }
    }

    override fun closing() {
        val left = ahead.getAndSet(Ahead.Closed)
        if (left is Ahead.Pending) discard(left)
    }

    /** What the read-ahead holds. */
    private sealed interface Ahead {
        object None : Ahead

        object Closed : Ahead

        class Pending(
            val at: Long,
            val done: CompletableDeferred<Outcome<PlatformBuffer>>,
        ) : Ahead
    }
}

internal class JvmWriteScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
    memory: BufferFactory,
) : JvmReadScope(path, channel, lane, memory),
    WriteScope {
    override suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount> =
        lane.run {
            var done = 0L
            try {
                if (openOrClosed()) return@run Outcome.failed(FileFailure.Closed)
                syncs.soFar().fold({ }, { return@run Outcome.failed(it) })
                fromMemory(from, memory) {
                    val bytes = it.jvmBytes()
                    while (bytes.hasRemaining()) done += channel.write(bytes, at.fromStart + done)
                }
                Outcome.ok(done.bytes)
            } catch (e: Exception) {
                val f = e.toFailure(path)
                Outcome.failed(if (f is FileFailure.NoSpace) FileFailure.NoSpace(done.bytes) else f)
            }
        }

    private fun openOrClosed(): Boolean = !channel.isOpen

    override suspend fun truncate(to: ByteCount): Outcome<Unit> =
        lane.run {
            openOr {
                syncs.soFar().fold({ }, { return@openOr Outcome.failed(it) })
                val size = channel.size()
                if (to.inWholeBytes < size) {
                    channel.truncate(to.inWholeBytes)
                } else if (to.inWholeBytes > size) {
                    // Extending: write one zero at the new last byte; the gap reads as zeros.
                    channel.write(ByteBuffer.allocate(1), to.inWholeBytes - 1)
                }
                Outcome.Ok
            }
        }

    override suspend fun sync(durability: Durability): Outcome<Durability> = inOrder.run { syncNow(durability) }
}

/** Where an append channel's last write ended. The channel's own `position()` is the file's size, which may be somebody else's write. */
internal fun interface WriteCursor {
    fun lastWriteEnd(): Long
}

/**
 * The cursor of [stream]'s descriptor. The JDK gives it only as a difference: `available` is the file's size less the cursor
 * (OpenJDK `io_util_md.c`, `handleAvailable`), so it is read between two equal sizes. Nothing is read from the file.
 */
internal class StreamCursor(
    stream: FileOutputStream,
) : WriteCursor {
    private val channel = stream.channel
    private val behind = FileInputStream(stream.fd)

    override fun lastWriteEnd(): Long {
        while (true) {
            val size = channel.size()
            val after = behind.available()
            if (channel.size() == size) return size - after
        }
    }
}

internal class JvmAppendScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
    private val cursor: WriteCursor,
    private val memory: BufferFactory,
) : JvmHandle(path, channel, lane),
    AppendScope {
    // What the last gather held, reused by the next: only the ordered lane touches it, and it names no buffer between calls.
    private var gather: Array<ByteBuffer> = emptyArray()

    // The end of the file after this scope's last append, if nobody else has added to it. Only the ordered lane touches it.
    private var end = channel.size()

    override suspend fun append(
        from: ReadBuffer,
        durability: Durability,
    ): Outcome<FilePosition> =
        inOrder.run {
            fromMemory(from, memory) {
                val bytes = it.jvmBytes()
                stored(durability, bytes.remaining().toLong()) { channel.write(bytes).toLong() }
            }
        }

    override suspend fun append(
        from: List<ReadBuffer>,
        durability: Durability,
    ): Outcome<FilePosition> =
        inOrder.run { if (allShowMemory(from)) gathered(from, durability) else gatheredThroughCopies(from, durability) }

    /** By index: an iterator would be an object for each append. */
    private fun allShowMemory(buffers: List<ReadBuffer>): Boolean {
        for (i in buffers.indices) if (!buffers[i].showsMemory()) return false
        return true
    }

    /** As [gathered], with a copy in the place of each buffer that shows no memory. */
    private fun gatheredThroughCopies(
        from: List<ReadBuffer>,
        durability: Durability,
    ): Outcome<FilePosition> {
        val lent = from.map { if (it.showsMemory()) it else copyOf(it, memory) }
        try {
            return gathered(lent, durability)
        } finally {
            for ((theirs, ours) in from.zip(lent)) {
                if (theirs === ours) continue
                theirs.position(theirs.position() + ours.position())
                ours.freeIfNeeded()
            }
        }
    }

    private fun gathered(
        from: List<ReadBuffer>,
        durability: Durability,
    ): Outcome<FilePosition> {
        val count = from.size
        if (gather.size < count) gather = Array(count) { NOTHING }
        val buffers = gather
        var total = 0L
        for (i in 0 until count) {
            val bytes = from[i].jvmBytes()
            buffers[i] = bytes
            total += bytes.remaining()
        }
        return try {
            // One writev for as many buffers as the system takes at once; what it left over goes in the next.
            stored(durability, total) { channel.write(buffers, 0, count) }
        } finally {
            for (i in 0 until count) buffers[i] = NOTHING
        }
    }

    /** Calls [write] until [total] bytes are in the file, syncs, and answers where the first of them landed. */
    private inline fun stored(
        durability: Durability,
        total: Long,
        write: () -> Long,
    ): Outcome<FilePosition> {
        var done = 0L
        var landed = end
        try {
            if (!channel.isOpen) return Outcome.failed(FileFailure.Closed)
            syncs.soFar().fold({ }, { return Outcome.failed(it) })
            if (total == 0L) landed = channel.size()
            while (done < total) {
                val stored = write()
                val isFirst = done == 0L
                done += stored
                if (isFirst) landed = began(stored)
            }
            end = landed + done
            val at = FilePosition.endOf(landed.bytes)
            return syncNow(durability)
                .atLeast(durability)
                .fold({ Outcome.ok(at) }, { Outcome.failed(appendFailure(at, done.bytes, it)) })
        } catch (e: Exception) {
            val f = e.toFailure(path)
            val why = if (f is FileFailure.NoSpace) FileFailure.NoSpace(done.bytes) else f
            return Outcome.failed(appendFailure(FilePosition.endOf(landed.bytes), done.bytes, why))
        }
    }

    /**
     * Where the write that just stored [stored] bytes began. When the file grew by exactly those since this scope's last append, nobody
     * else wrote; otherwise the cursor knows. (A file somebody cuts while others append to it has no places that stay true.)
     */
    private fun began(stored: Long): Long = if (channel.size() == end + stored) end else cursor.lastWriteEnd() - stored

    override suspend fun sync(durability: Durability): Outcome<Durability> = inOrder.run { syncNow(durability) }

    private companion object {
        val NOTHING: ByteBuffer = ByteBuffer.allocate(0)
    }
}

/** The lane the process's [FileSystem.System] uses: `min(cores, 8)` platform threads, 256 calls queued or running. */
internal fun newJvmLane(): FileLane {
    val threads = minOf(Runtime.getRuntime().availableProcessors(), 8).coerceAtLeast(1)
    val count = AtomicInteger()
    val factory =
        ThreadFactory { r ->
            Thread(r, "file-lane-${count.incrementAndGet()}").apply { isDaemon = true }
        }
    val pool = ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, ArrayBlockingQueue(256), factory)
    pool.allowCoreThreadTimeOut(true)
    return FileLane(pool.asCoroutineDispatcher(), capacity = 256)
}
