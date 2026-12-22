@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.ReadOnlyFileSystemException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant

/**
 * The JVM and Android engine: `FileChannel` positioned calls on a [FileLane] of platform threads (never virtual threads, never
 * `Dispatchers.IO`, which is unbounded and shared with the program). Every blocking call, `open` and `stat` included, runs on
 * the lane.
 *
 * Failures come from the JDK's exception types; the JDK gives no errno, so the few that arrive only as a
 * [FileSystemException] reason are read from the reason text `strerror` gives (OpenJDK `UnixException.translateToIOException`
 * builds it from `strerror(errno)`; on Windows from the system message). A reason no case knows is [FileFailure.Os] with
 * [OsCode] 0, which no errno takes: the JDK did not say.
 */
@ExperimentalIoApi
internal class JvmFileEngine(
    private val lane: FileLane,
) : FileEngine {
    private fun path(p: FilePath): Path = Paths.get(p.text)

    override suspend fun openRead(path: FilePath): Outcome<ReadScope> =
        lane.run {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                Outcome.ok(JvmReadScope(path, FileChannel.open(p, StandardOpenOption.READ), lane) as ReadScope)
            }
        }

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope> =
        lane.run {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                Outcome.ok(
                    JvmWriteScope(
                        path,
                        FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE, *create.options()),
                        lane,
                    ) as WriteScope,
                )
            }
        }

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope> =
        lane.run {
            guard(path) {
                val p = path(path)
                if (Files.isDirectory(p)) return@guard Outcome.failed(FileFailure.WrongKind(path, FileKind.Directory))
                Outcome.ok(JvmAppendScope(path, FileChannel.open(p, StandardOpenOption.APPEND, *create.options()), lane) as AppendScope)
            }
        }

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
                Outcome.ok(FileMetadata(a.size().bytes, kind, Instant.fromEpochMilliseconds(a.lastModifiedTime().toMillis())))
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
                Outcome.failed(e.toFailure(from))
            }
        }

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit> =
        lane.run {
            guard(dir) {
                val base = path(dir)
                if (Files.exists(base) && !Files.isDirectory(base)) return@guard Outcome.failed(FileFailure.WrongKind(dir, FileKind.File))
                Files.newDirectoryStream(base).use { entries ->
                    for (entry in entries) {
                        val a = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        val kind =
                            when {
                                a.isRegularFile -> FileKind.File
                                a.isDirectory -> FileKind.Directory
                                else -> FileKind.Other
                            }
                        // Joined with the contract's separator, whatever the platform's own is (Windows lists `\`).
                        val child = FilePath.of(if (dir.text.endsWith("/")) dir.text + entry.fileName else dir.text + "/" + entry.fileName)
                        child.fold({ block(it, kind) }, { return@guard Outcome.failed(it) })
                    }
                }
                Outcome.Ok
            }
        }
}

/** Runs [body], answering what it answers, or the typed failure of the exception it threw. */
private inline fun <T> guard(
    at: FilePath,
    body: () -> Outcome<T>,
): Outcome<T> =
    try {
        body()
    } catch (e: Exception) {
        Outcome.failed(e.toFailure(at))
    }

/** The typed failure of a JDK file exception. See [JvmFileEngine] for where the reason texts come from. */
internal fun Exception.toFailure(at: FilePath): Failure =
    when (this) {
        is NoSuchFileException -> FileFailure.NotFound(at)
        is FileAlreadyExistsException -> FileFailure.AlreadyExists(at)
        is java.nio.file.AccessDeniedException -> FileFailure.AccessDenied(at)
        is DirectoryNotEmptyException -> FileFailure.NotEmpty(at)
        is NotDirectoryException -> FileFailure.WrongKind(at, FileKind.File)
        is ReadOnlyFileSystemException -> FileFailure.ReadOnlyVolume
        is ClosedChannelException, is AsynchronousCloseException -> FileFailure.Closed
        is FileSystemException -> reasonFailure(at, reason.orEmpty(), ByteCount.ZERO)
        is IOException -> reasonFailure(at, message.orEmpty(), ByteCount.ZERO)
        is SecurityException -> FileFailure.AccessDenied(at)
        else -> FileFailure.Os(OsCode(0))
    }

private fun reasonFailure(
    at: FilePath,
    reason: String,
    written: ByteCount,
): Failure =
    when {
        reason.contains("No space left", ignoreCase = true) ||
            reason.contains("Disk quota", ignoreCase = true) ||
            reason.contains("not enough space", ignoreCase = true) -> FileFailure.NoSpace(written)
        reason.contains(
            "Too many open files",
            ignoreCase = true,
        ) -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.Process))
        reason.contains(
            "File table overflow",
            ignoreCase = true,
        ) -> FileFailure.OutOfDescriptors(descriptorExhaustion(DescriptorTable.System))
        reason.contains("Is a directory", ignoreCase = true) -> FileFailure.WrongKind(at, FileKind.Directory)
        reason.contains("Not a directory", ignoreCase = true) -> FileFailure.WrongKind(at, FileKind.File)
        reason.contains("Read-only file system", ignoreCase = true) -> FileFailure.ReadOnlyVolume
        reason.contains("cross-device", ignoreCase = true) -> FileFailure.CrossDevice(at, at)
        reason.contains("Permission denied", ignoreCase = true) -> FileFailure.AccessDenied(at)
        else -> FileFailure.Os(OsCode(0))
    }

private fun WriteBuffer.jvmBytes(): ByteBuffer = ((this as ReadBuffer).unwrapFully() as BaseJvmBuffer).byteBuffer

private fun ReadBuffer.jvmBytes(): ByteBuffer = (unwrapFully() as BaseJvmBuffer).byteBuffer

private open class JvmHandle(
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

    suspend fun close() {
        if (closed.compareAndSet(false, true)) {
            // Closing never waits for the lane: it is one non-blocking call, and a read in flight answers Closed.
            try {
                channel.close()
            } catch (_: IOException) {
                // The descriptor is released either way.
            }
        }
    }

    fun syncNow(durability: Durability): Outcome<Unit> =
        openOr {
            when (durability) {
                Durability.None -> Unit
                // The JDK's force(false) is fdatasync on Linux and F_FULLFSYNC on macOS (stronger than Ordered asks).
                Durability.Ordered -> channel.force(false)
                Durability.Flushed -> channel.force(true)
            }
            Outcome.Ok
        }
}

private open class JvmReadScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
) : JvmHandle(path, channel, lane),
    ReadScope {
    override suspend fun size(): Outcome<ByteCount> = lane.run { openOr { Outcome.ok(channel.size().bytes) } }

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt> =
        lane.run {
            openOr {
                val bytes = into.jvmBytes()
                val got = channel.read(bytes, at.fromStart)
                Outcome.ok(if (got <= 0) ReadAt.End else ReadAt.got(got))
            }
        }
}

private class JvmWriteScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
) : JvmReadScope(path, channel, lane),
    WriteScope {
    override suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount> =
        lane.run {
            val bytes = from.jvmBytes()
            var done = 0L
            try {
                if (openOrClosed()) return@run Outcome.failed(FileFailure.Closed)
                while (bytes.hasRemaining()) done += channel.write(bytes, at.fromStart + done)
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

    override suspend fun sync(durability: Durability): Outcome<Unit> = lane.run { syncNow(durability) }
}

private class JvmAppendScope(
    path: FilePath,
    channel: FileChannel,
    lane: FileLane,
) : JvmHandle(path, channel, lane),
    AppendScope {
    override suspend fun append(
        from: ReadBuffer,
        durability: Durability,
    ): Outcome<FilePosition> =
        lane.run {
            val bytes = from.jvmBytes()
            var done = 0L
            try {
                if (!channel.isOpen) return@run Outcome.failed(FileFailure.Closed)
                while (bytes.hasRemaining()) done += channel.write(bytes)
                // An append channel's position is the end after the write; the bytes landed just before it.
                val landed = FilePosition.endOf(channel.position().bytes).backBy(done.bytes)
                syncNow(durability).fold({ Outcome.ok(landed) }, { Outcome.failed(it) })
            } catch (e: Exception) {
                val f = e.toFailure(path)
                Outcome.failed(if (f is FileFailure.NoSpace) FileFailure.NoSpace(done.bytes) else f)
            }
        }

    override suspend fun sync(durability: Durability): Outcome<Unit> = lane.run { syncNow(durability) }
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
