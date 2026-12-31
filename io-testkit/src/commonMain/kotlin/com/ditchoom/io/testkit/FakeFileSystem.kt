@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.file.AppendScope
import com.ditchoom.file.Create
import com.ditchoom.file.DirectoryNotSynced
import com.ditchoom.file.Durability
import com.ditchoom.file.FileEngine
import com.ditchoom.file.FileFailure
import com.ditchoom.file.FileKind
import com.ditchoom.file.FileLock
import com.ditchoom.file.FileMetadata
import com.ditchoom.file.FileNotAppended
import com.ditchoom.file.FileNotClosed
import com.ditchoom.file.FileNotOpened
import com.ditchoom.file.FileNotRead
import com.ditchoom.file.FileNotSynced
import com.ditchoom.file.FileNotWritten
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.Missing
import com.ditchoom.file.PathNotChanged
import com.ditchoom.file.PathNotRead
import com.ditchoom.file.ReadAt
import com.ditchoom.file.ReadScope
import com.ditchoom.file.WriteScope
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** Whether a [call] can answer [why]: the family of failures that call names. A sync says any, since it is the reason of a [FileFailure.SyncFailed] (but a [FileFailure.Busy] is answered as it is). */
private fun FileCall.names(why: FileFailure): Boolean =
    when (this) {
        FileCall.OpenRead, FileCall.OpenWrite, FileCall.OpenAppend, FileCall.Lock -> why is FileNotOpened
        FileCall.Metadata, FileCall.List -> why is PathNotRead
        FileCall.CreateDirectories, FileCall.Delete, FileCall.Move -> why is PathNotChanged
        FileCall.Size, FileCall.Read -> why is FileNotRead
        FileCall.Write, FileCall.Truncate -> why is FileNotWritten
        FileCall.Append -> why is FileNotAppended
        FileCall.Sync -> true
        FileCall.Close -> why is FileNotClosed
        FileCall.SyncDirectory -> why is DirectoryNotSynced
    }

/** The calls of [FileSystem] and its handles a test can make fail with [FakeFileSystem.failNext]. */
@ExperimentalIoApi
enum class FileCall {
    OpenRead,
    OpenWrite,
    OpenAppend,
    Metadata,
    CreateDirectories,
    Delete,
    Move,
    List,
    Size,
    Read,
    Write,
    Append,
    Truncate,
    Sync,

    /** The close that ends a block: the file is let go all the same. */
    Close,

    /** [FileSystem.syncDirectory]. */
    SyncDirectory,

    /** [lock][com.ditchoom.file.lock]. */
    Lock,
}

/** One [Durability] sync a handle or a directory was asked for, in the order they came. */
@ExperimentalIoApi
class FakeSync(
    val path: FilePath,
    val durability: Durability,
) {
    override fun toString(): String = "FakeSync($path, $durability)"
}

/**
 * A [FileEngine] in memory, whose [system] is the [FileSystem], with no disk and no thread, which follows the contract (the same [com.ditchoom.file.FileFailure]
 * for the same mistake, a write past the end zero-filling its gap, a rename replacing its target) and that a test makes
 * fail on purpose:
 *
 * - [capacity]: the volume holds that many bytes in all ([Extent.Bytes]; [Extent.ToEnd] is no limit); a write that does not fit stores the bytes that do, and answers
 *   [FileFailure.NoSpace] with how many (ENOSPC at byte N).
 * - [descriptorLimit]: at most that many handles open at once; one more is [FileFailure.OutOfDescriptors] (EMFILE).
 * - [shortReads]: a read returns at most that many bytes, however much room it has.
 * - [slow]: every call waits that long first, on the scheduler the test runs on (virtual under `runTest`).
 * - [failNext]: the next calls of one kind fail with any failure. A failed [FileCall.Sync], asked for by itself or by an append, is
 *   [FileFailure.SyncFailed] and stays with the handle, as on a real disk.
 * - [keeps]: the volume keeps no more than that durability: a call that asks for more is [FileFailure.NotDurable].
 * - [readOnly]: every change is [FileFailure.ReadOnlyVolume].
 *
 * Every path is absolute whether or not it starts with `/`, and `.` and `..` segments are resolved in the path itself. The
 * handles and calls are safe from many coroutines: each call is one step.
 */
@ExperimentalIoApi
class FakeFileSystem(
    private val now: () -> Instant = { Clock.System.now() },
) : FileEngine {
    /** The [FileSystem] over this volume: what a program is handed, and what a test calls `read`, `write`, `append` and `replace` on. */
    val system: FileSystem = FileSystem(this)

    private sealed class Node(
        var modified: Instant,
    ) {
        class Dir(
            modified: Instant,
        ) : Node(modified) {
            val children = HashMap<String, Node>()
        }

        class Data(
            modified: Instant,
        ) : Node(modified) {
            var bytes: PlatformBuffer = BufferFactory.managed().allocate(MINIMUM.bytes)
            var size: Int = 0
        }
    }

    private class Scripted(
        val call: FileCall,
        val why: Failure,
        var times: Int,
    )

    private val lock = Mutex()
    private val root = Node.Dir(now())
    private val scripted = ArrayList<Scripted>()
    private var opened = 0
    private var syncLog = ArrayList<FakeSync>()

    /** The most bytes the volume holds across every file. */
    var capacity: Extent = Extent.ToEnd

    /** The most handles open at once. */
    var descriptorLimit: Int = Int.MAX_VALUE

    /** The most bytes one read returns; at least one. */
    var shortReads: Int = Int.MAX_VALUE
        set(value) {
            require(value >= 1) { "a read returns at least one byte" }
            field = value
        }

    /** What every call waits before it runs. */
    var slow: Duration = Duration.ZERO

    /** Whether the volume refuses every change. */
    var readOnly: Boolean = false

    /** The strongest durability the volume keeps: what asks for more fails with [FileFailure.NotDurable], as on a network volume. */
    var keeps: Durability = Durability.OnDisk

    /** How many handles are open now. */
    val openHandles: Int get() = opened

    /** The [Durability] syncs asked for so far, in order. */
    val syncs: List<FakeSync> get() = syncLog.toList()

    /**
     * The next [times] calls of kind [call] fail with [why], which must be one of the failures that call can answer
     * ([FileNotOpened] for an open, [PathNotChanged] for a delete, and so on; any failure for a [FileCall.Sync], which says it is
     * the reason a sync failed): a test cannot make the fake answer what no engine can.
     */
    fun failNext(
        call: FileCall,
        why: FileFailure,
        times: Int = 1,
    ) {
        require(call.names(why)) { "a $call cannot answer $why: it is none of the failures that call names" }
        scripted += Scripted(call, why, times)
    }

    /** Makes the file at [path] hold [text] (UTF-8), and the directories above it. */
    fun put(
        path: FilePath,
        text: String,
    ) {
        val bytes = BufferFactory.managed().allocate((text.length * 3).bytes)
        bytes.writeText(text)
        bytes.resetForRead()
        put(path, bytes)
    }

    /** Makes the file at [path] hold [content], and the directories above it. */
    fun put(
        path: FilePath,
        content: ReadBuffer,
    ) {
        val parts = segments(path.text)
        var dir = root
        for (part in parts.dropLast(1)) dir = dir.children.getOrPut(part) { Node.Dir(now()) } as Node.Dir
        val file = Node.Data(now())
        dir.children[parts.last()] = file
        store(file, 0, content)
    }

    /** What the file at [path] holds as UTF-8 text, or null when there is no file there. */
    fun text(path: FilePath): String? {
        val file = find(segments(path.text)) as? Node.Data ?: return null
        val bytes = file.bytes
        bytes.position(0)
        bytes.setLimit(file.size)
        val text = bytes.readText(file.size)
        bytes.setLimit(bytes.capacity)
        bytes.position(0)
        return text
    }

    /** The paths of every file, in order, as `/a/b`. */
    fun files(): List<FilePath> {
        val out = ArrayList<FilePath>()

        fun walk(
            dir: Node.Dir,
            at: FilePath,
        ) {
            for (name in dir.children.keys.sorted()) {
                val path = at.resolve(name).getOrElse { continue }
                when (val child = dir.children.getValue(name)) {
                    is Node.Dir -> walk(child, path)
                    is Node.Data -> out += path
                }
            }
        }
        walk(root, FilePath.Root)
        return out
    }

    @InternalIoApi
    override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> = openRead(path, BufferPool.io)

    private suspend fun openRead(
        path: FilePath,
        memory: BufferFactory,
    ): Outcome<ReadScope, FileNotOpened> =
        step(FileCall.OpenRead) {
            open(path, FileCall.OpenRead) { file -> ReadHandle(path, file, memory) }
        }.named()

    /** The same volume, whose open files take their memory from [factory]. */
    private inner class With(
        private val factory: BufferFactory,
    ) : FileEngine by this@FakeFileSystem {
        override suspend fun openRead(path: FilePath): Outcome<ReadScope, FileNotOpened> = openRead(path, factory)

        override suspend fun openWrite(
            path: FilePath,
            create: Create,
        ): Outcome<WriteScope, FileNotOpened> = openWrite(path, create, factory)

        override fun withBufferFactory(factory: BufferFactory): FileEngine = With(factory)
    }

    @InternalIoApi
    override fun withBufferFactory(factory: BufferFactory): FileEngine = With(factory)

    @InternalIoApi
    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope, FileNotOpened> = openWrite(path, create, BufferPool.io)

    private suspend fun openWrite(
        path: FilePath,
        create: Create,
        memory: BufferFactory,
    ): Outcome<WriteScope, FileNotOpened> =
        step(FileCall.OpenWrite) {
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            open(path, FileCall.OpenWrite, create) { file -> WriteHandle(path, file, memory) }
        }.named()

    /** The fake keeps no permissions: the new file is made as [openWrite] with [Create.New] makes it. */
    @InternalIoApi
    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, FileNotOpened> = openWrite(path, Create.New)

    @InternalIoApi
    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope, FileNotOpened> =
        step(FileCall.OpenAppend) {
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            open(path, FileCall.OpenAppend, create) { file -> Appender(path, file) }
        }.named()

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata, PathNotRead> =
        step(FileCall.Metadata) {
            when (val node = find(path.segments)) {
                null -> Outcome.failed(FileFailure.NotFound(path))
                is Node.Dir -> Outcome.ok(FileMetadata(ByteCount.ZERO, FileKind.Directory, node.modified))
                is Node.Data -> Outcome.ok(FileMetadata(node.size.bytes, FileKind.File, node.modified))
            }
        }.named()

    override suspend fun createDirectories(path: FilePath): Outcome<Unit, PathNotChanged> =
        step(FileCall.CreateDirectories) {
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            var dir: Node.Dir = root
            for (part in path.segments) {
                when (val child = dir.children[part]) {
                    null -> dir = Node.Dir(now()).also { dir.children[part] = it }
                    is Node.Dir -> dir = child
                    is Node.Data -> return@step Outcome.failed(FileFailure.WrongKind(path, FileKind.File))
                }
            }
            Outcome.Ok
        }.named()

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, PathNotChanged> =
        step(FileCall.Delete) {
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            val parts = path.segments
            val parent = if (parts.isEmpty()) null else find(parts.dropLast(1)) as? Node.Dir
            val node = parent?.children?.get(parts.lastOrNull())
            when {
                parent == null || node == null -> if (missing == Missing.Ignore) Outcome.Ok else Outcome.failed(FileFailure.NotFound(path))
                node is Node.Dir && node.children.isNotEmpty() -> Outcome.failed(FileFailure.NotEmpty(path))
                else -> {
                    parent.children.remove(parts.last())
                    Outcome.Ok
                }
            }
        }.named()

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, PathNotChanged> =
        step(FileCall.Move) {
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            val source = from.segments
            val target = to.segments
            val sourceParent = if (source.isEmpty()) null else find(source.dropLast(1)) as? Node.Dir
            val node = sourceParent?.children?.get(source.lastOrNull()) ?: return@step Outcome.failed(FileFailure.NotFound(from))
            val targetParent =
                (if (target.isEmpty()) null else find(target.dropLast(1)) as? Node.Dir)
                    ?: return@step Outcome.failed(FileFailure.NotFound(to))
            val existing = targetParent.children[target.last()]
            when {
                existing is Node.Dir && node !is Node.Dir -> return@step Outcome.failed(FileFailure.WrongKind(to, FileKind.Directory))
                existing is Node.Data && node is Node.Dir -> return@step Outcome.failed(FileFailure.WrongKind(to, FileKind.File))
                existing is Node.Dir && existing.children.isNotEmpty() -> return@step Outcome.failed(FileFailure.NotEmpty(to))
            }
            sourceParent.children.remove(source.last())
            targetParent.children[target.last()] = node
            Outcome.Ok
        }.named()

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, PathNotRead> =
        step(FileCall.List) {
            val node =
                when (val found = find(dir.segments)) {
                    null -> return@step Outcome.failed(FileFailure.NotFound(dir))
                    is Node.Data -> return@step Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
                    is Node.Dir -> found
                }
            for (name in node.children.keys.sorted()) {
                val child = dir.resolve(name).fold({ it }, { return@step Outcome.failed(it) })
                block(child, if (node.children.getValue(name) is Node.Dir) FileKind.Directory else FileKind.File)
            }
            Outcome.Ok
        }.named()

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, DirectoryNotSynced> {
        if (durability == Durability.InSystem) return Outcome.ok(durability)
        return step(FileCall.SyncDirectory) {
            when (find(dir.segments)) {
                null -> Outcome.failed(FileFailure.NotFound(dir))
                is Node.Data -> Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
                is Node.Dir -> {
                    syncLog.add(FakeSync(dir, durability))
                    Outcome.ok(minOf(durability, keeps))
                }
            }
        }.named()
    }

    private val locked = HashSet<Node.Data>()

    /** The lock files of the platform engines: `.lock` in a directory, `<name>.lock` beside a file. */
    override suspend fun lock(path: FilePath): Outcome<FileLock, FileNotOpened> =
        step(FileCall.Lock) {
            val parts = path.segments
            val node = find(parts) ?: return@step Outcome.failed(FileFailure.NotFound(path))
            if (readOnly) return@step Outcome.failed(FileFailure.ReadOnlyVolume)
            val dir = if (node is Node.Dir) node else find(parts.dropLast(1)) as Node.Dir
            val name = if (node is Node.Dir) ".lock" else "${parts.last()}.lock"
            val file = dir.children.getOrPut(name) { Node.Data(now()) }
            when {
                file !is Node.Data -> Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                !locked.add(file) -> Outcome.failed(FileFailure.Locked(path))
                else -> Outcome.ok(FileLock(path) { lock.withLock { locked.remove(file) } })
            }
        }.named()

    // --- the machinery ---

    /** One call of a handle that takes its scripted failures itself. */
    private suspend inline fun <R> stepOfHandle(crossinline body: () -> Outcome<R, Failure>): Outcome<R, Failure> {
        if (slow > Duration.ZERO) delay(slow)
        return lock.withLock { body() }
    }

    /** One call: it waits [slow], then runs under the lock unless a scripted failure takes it. */
    private suspend inline fun <R> step(
        call: FileCall,
        crossinline body: () -> Outcome<R, Failure>,
    ): Outcome<R, Failure> {
        if (slow > Duration.ZERO) delay(slow)
        return lock.withLock {
            val why = scriptedFailure(call)
            if (why != null) Outcome.failed(why) else body()
        }
    }

    private fun scriptedFailure(call: FileCall): Failure? {
        val at = scripted.indexOfFirst { it.call == call }
        if (at < 0) return null
        val next = scripted[at]
        if (--next.times <= 0) scripted.removeAt(at)
        return next.why
    }

    private fun <H> open(
        path: FilePath,
        call: FileCall,
        create: Create = Create.Existing,
        make: (Node.Data) -> H,
    ): Outcome<H, Failure> {
        val parts = path.segments
        val parent =
            (if (parts.isEmpty()) null else find(parts.dropLast(1)))
                ?: return Outcome.failed(FileFailure.NotFound(path))
        if (parent !is Node.Dir) return Outcome.failed(FileFailure.WrongKind(path, FileKind.File))
        val existing = parent.children[parts.last()]
        val file =
            when {
                existing != null && create == Create.New -> return Outcome.failed(FileFailure.AlreadyExists(path))
                existing is Node.Dir -> return Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                existing is Node.Data -> existing
                create == Create.Existing -> return Outcome.failed(FileFailure.NotFound(path))
                else -> Node.Data(now()).also { parent.children[parts.last()] = it }
            }
        if (opened >= descriptorLimit) {
            return Outcome.failed(
                FileFailure.OutOfDescriptors(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(descriptorLimit.toLong()))),
            )
        }
        opened++
        return Outcome.ok(make(file))
    }

    private fun find(parts: List<String>): Node? {
        var node: Node = root
        for (part in parts) node = (node as? Node.Dir)?.children?.get(part) ?: return null
        return node
    }

    private fun used(): Long {
        var total = 0L

        fun walk(dir: Node.Dir) {
            for (child in dir.children.values) if (child is Node.Dir) walk(child) else total += (child as Node.Data).size
        }
        walk(root)
        return total
    }

    /** Stores all of [from] at [at]; the bytes that fit under [capacity] when it does not all fit, and how many that was. */
    private fun store(
        file: Node.Data,
        at: Long,
        from: ReadBuffer,
    ): Outcome<ByteCount, Failure> {
        val want = from.remaining()
        val grows = maxOf(0L, at + want - file.size)
        val limit = capacity
        val room = if (limit is Extent.Bytes) (limit.count.inWholeBytes - used()).coerceAtLeast(0L) else Long.MAX_VALUE
        val fits = if (grows <= room) want else (want - (grows - room)).toInt().coerceAtLeast(0)
        if (fits > 0) {
            val end = (at + fits).toInt()
            ensure(file, end)
            if (at > file.size) zero(file, file.size, at.toInt())
            val limit = from.limit()
            from.setLimit(from.position() + fits)
            file.bytes.position(at.toInt())
            file.bytes.write(from)
            from.setLimit(limit)
            file.bytes.position(0)
            if (end > file.size) file.size = end
            file.modified = now()
        }
        return if (fits == want) Outcome.ok(want.bytes) else Outcome.failed(FileFailure.NoSpace(fits.bytes))
    }

    private fun ensure(
        file: Node.Data,
        size: Int,
    ) {
        if (size <= file.bytes.capacity) return
        val bigger = BufferFactory.managed().allocate(maxOf(size, file.bytes.capacity * 2).bytes)
        bigger.position(0)
        bigger.fill(0.toByte())
        bigger.position(0)
        file.bytes.position(0)
        file.bytes.setLimit(file.size)
        bigger.write(file.bytes)
        file.bytes.setLimit(file.bytes.capacity)
        bigger.position(0)
        bigger.setLimit(bigger.capacity)
        file.bytes = bigger
    }

    private fun zero(
        file: Node.Data,
        from: Int,
        to: Int,
    ) {
        if (to <= from) return
        ensure(file, to)
        file.bytes.position(from)
        file.bytes.setLimit(to)
        file.bytes.fill(0.toByte())
        file.bytes.setLimit(file.bytes.capacity)
        file.bytes.position(0)
    }

    /** A handle's syncs, until one fails: the engine's own rule, that a file with a failed sync takes nothing more. */
    private inner class Syncs(
        private val path: FilePath,
    ) {
        private var broken: Outcome<Unit, Failure> = Outcome.Ok

        fun check(): Outcome<Unit, Failure> = broken

        fun sync(durability: Durability): Outcome<Durability, Failure> {
            broken.fold({ }, { return Outcome.failed(it) })
            if (durability == Durability.InSystem) return Outcome.ok(durability)
            val why = scriptedFailure(FileCall.Sync)
            // A lane that is full refused the call before any sync was tried: the file is as sound as it was.
            if (why === FileFailure.Busy) return Outcome.failed(why)
            if (why != null) {
                broken = Outcome.failed(FileFailure.SyncFailed(why))
            } else {
                syncLog.add(FakeSync(path, durability))
            }
            return broken.fold({
                if (keeps >= durability) Outcome.ok(durability) else Outcome.failed(FileFailure.NotDurable(durability, keeps))
            }, { Outcome.failed(it) })
        }
    }

    private open inner class ReadHandle(
        final override val path: FilePath,
        protected val file: Node.Data,
        final override val bufferFactory: BufferFactory,
    ) : ReadScope {
        protected var closed = false

        override suspend fun size(): Outcome<ByteCount, FileNotRead> =
            step(FileCall.Size) { if (closed) Outcome.failed(FileFailure.Closed) else Outcome.ok(file.size.bytes) }.named()

        override suspend fun read(
            at: FilePosition,
            into: WriteBuffer,
        ): Outcome<ReadAt, FileNotRead> {
            if (!into.hasRemaining()) return Outcome.ok(ReadAt.NoRoom)
            return step(FileCall.Read) {
                when {
                    closed -> Outcome.failed(FileFailure.Closed)
                    at.fromStart >= file.size -> Outcome.ok(ReadAt.End)
                    else -> {
                        val count = minOf(into.remaining().toLong(), shortReads.toLong(), file.size - at.fromStart).toInt()
                        file.bytes.position(at.fromStart.toInt())
                        file.bytes.setLimit(at.fromStart.toInt() + count)
                        into.write(file.bytes)
                        file.bytes.setLimit(file.bytes.capacity)
                        file.bytes.position(0)
                        Outcome.ok(ReadAt.got(count))
                    }
                }
            }.named()
        }

        override suspend fun close(): Outcome<Unit, FileNotClosed> =
            lock
                .withLock {
                    if (closed) return@withLock Outcome.Ok
                    closed = true
                    opened--
                    val why = scriptedFailure(FileCall.Close)
                    if (why == null) Outcome.Ok else Outcome.failed(why)
                }.named()
    }

    private inner class WriteHandle(
        path: FilePath,
        file: Node.Data,
        memory: BufferFactory,
    ) : ReadHandle(path, file, memory),
        WriteScope {
        private val syncs = Syncs(path)

        override suspend fun write(
            at: FilePosition,
            from: ReadBuffer,
        ): Outcome<ByteCount, FileNotWritten> =
            step(FileCall.Write) {
                when {
                    closed -> Outcome.failed(FileFailure.Closed)
                    readOnly -> Outcome.failed(FileFailure.ReadOnlyVolume)
                    else -> syncs.check().fold({ store(file, at.fromStart, from) }, { Outcome.failed(it) })
                }
            }.named()

        override suspend fun truncate(to: ByteCount): Outcome<Unit, FileNotWritten> =
            step(FileCall.Truncate) {
                when {
                    closed -> Outcome.failed(FileFailure.Closed)
                    readOnly -> Outcome.failed(FileFailure.ReadOnlyVolume)
                    else -> {
                        syncs.check().fold({ }, { return@step Outcome.failed(it) })
                        val size = to.toIntOrThrow()
                        if (size > file.size) zero(file, file.size, size)
                        file.size = size
                        file.modified = now()
                        Outcome.Ok
                    }
                }
            }.named()

        override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
            stepOfHandle { if (closed) Outcome.failed(FileFailure.Closed) else syncs.sync(durability) }.named()
    }

    private inner class Appender(
        override val path: FilePath,
        private val file: Node.Data,
    ) : AppendScope {
        private var closed = false

        private fun failed(
            at: FilePosition,
            stored: ByteCount,
            why: Failure,
        ): Failure = if (stored == ByteCount.ZERO) why else FileFailure.AppendFailed(at, stored, why)

        private val syncs = Syncs(path)

        override suspend fun append(
            from: ReadBuffer,
            durability: Durability,
        ): Outcome<FilePosition, FileNotAppended> = append(listOf(from), durability)

        override suspend fun append(
            from: List<ReadBuffer>,
            durability: Durability,
        ): Outcome<FilePosition, FileNotAppended> =
            step(FileCall.Append) {
                when {
                    closed -> Outcome.failed(FileFailure.Closed)
                    readOnly -> Outcome.failed(FileFailure.ReadOnlyVolume)
                    else -> {
                        syncs.check().fold({ }, { return@step Outcome.failed(it) })
                        val landed = FilePosition.endOf(file.size.bytes)
                        var done = 0L
                        for (buffer in from) {
                            done +=
                                store(file, file.size.toLong(), buffer).fold({ it.inWholeBytes }, { why ->
                                    val fitted = if (why is FileFailure.NoSpace) why.written.inWholeBytes else 0L
                                    val stored = (done + fitted).bytes
                                    return@step Outcome.failed(failed(landed, stored, FileFailure.NoSpace(stored)))
                                })
                        }
                        syncs.sync(durability).fold({ Outcome.ok(landed) }, { Outcome.failed(failed(landed, done.bytes, it)) })
                    }
                }
            }.named()

        override suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced> =
            stepOfHandle { if (closed) Outcome.failed(FileFailure.Closed) else syncs.sync(durability) }.named()

        override suspend fun close(): Outcome<Unit, FileNotClosed> =
            lock
                .withLock {
                    if (closed) return@withLock Outcome.Ok
                    closed = true
                    opened--
                    val why = scriptedFailure(FileCall.Close)
                    if (why == null) Outcome.Ok else Outcome.failed(why)
                }.named()
    }

    private companion object {
        val MINIMUM = 64

        /**
         * This answer as the narrower one the call names. Every failure the fake makes is one of them (a scripted one is checked when it is
         * scripted), so a cast that fails is a defect of the fake, and a test that meets it is red.
         */
        @Suppress("UNCHECKED_CAST")
        inline fun <T, reified F : Failure> Outcome<T, Failure>.named(): Outcome<T, F> =
            fold({ this as Outcome<T, F> }, { Outcome.failed(it as F) })

        /** [path]'s segments, with `.` and `..` resolved in the text. */
        fun segments(path: String): List<String> {
            val out = ArrayList<String>()
            for (part in path.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                    else -> out += part
                }
            }
            return out
        }
    }
}
