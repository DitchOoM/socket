@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlin.contracts.ExperimentalContracts::class)
@file:MustUseReturnValues

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.Outcome
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration

/** How much of a file one read of a [FileReader] asks for. */
private val ReadChunk: ByteCount = 64.KiB

/** The largest chunk a long stream grows to. */
private val MaxReadChunk: ByteCount = 1024.KiB

/**
 * A stream over part of a file, with every [ByteIn] verb: [com.ditchoom.io.read], `readEach`, `receive`. It has its own
 * cursor and reads one chunk at a time, so a file larger than memory is read in place a chunk at a time. At the end of the
 * range its reads answer [End.PeerFinished], as a socket's do at a FIN. A file somebody cuts while it is streamed does not end like
 * that: its reads answer [End.Lost] with [FileLoss.CutShort]. A file never makes a read wait: [readPolicy] does not bound a disk.
 */
@ExperimentalIoApi
class FileReader internal constructor(
    file: ReadScope,
    from: FilePosition,
    extent: Extent,
    memory: BufferFactory,
) : ByteIn {
    private val chunks = FileChunks(file, from, extent, memory, this)

    override val readPolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(chunks, memory = memory, clock = MonotonicClock)

    /** The file is closed: the stream ends as closed by us, and what it holds goes back. */
    internal fun end() = scopedReads.close()

    /** Where the next chunk will be read from: after everything the verbs have taken from the file, and the bytes they hold. */
    val position: FilePosition get() = chunks.at
}

/**
 * The stream of the file from [from], as far as [extent]. It is good for the scope's block: after it the stream ends as
 * [End.WeClosed], as a socket's does after its own close, and the bytes it held unread are given back.
 *
 * Memory: a chunk is 64 KiB, growing to 1 MiB while reads come back full, taken from [memory] and the caller's to free. Where
 * the engine reads ahead (the JVM's, after two reads in sequence) an open file being streamed holds one chunk more: the one
 * read ahead, given back if it is not asked for by the time the scope closes. POSIX and Node read one chunk at a time.
 */
@ExperimentalIoApi
fun ReadScope.reader(
    from: FilePosition = FilePosition.Start,
    extent: Extent = Extent.ToEnd,
    memory: BufferFactory = bufferFactory,
): FileReader = FileReader(this, from, extent, memory)

/** The chunks of a file range, one read each. */
internal class FileChunks(
    private val file: ReadScope,
    start: FilePosition,
    extent: Extent,
    private val memory: BufferFactory,
    private val reader: FileReader,
) : ChunkReads {
    var at: FilePosition = start
        private set
    private var left: Long = if (extent is Extent.Bytes) extent.count.inWholeBytes else Long.MAX_VALUE

    private val reach = Reach(file, start, extent)

    // Every read is a hop to the file lane, so a stream that keeps going reads bigger chunks: 64 KiB, doubling to 1 MiB while the
    // reads come back full. The chunk is taken from the injected factory per read and handed on to the caller, as before.
    private var grown: Long = ReadChunk.inWholeBytes

    /** What the reader may hold of the file, which is then to end it ([OpenStreams]). */
    private enum class Holds { Nothing, Chunks, More }

    private var holds = Holds.Nothing

    /** How many chunks were answered and are not back. */
    private var out = 0

    override fun giveBack(bytes: ReadBuffer) {
        out--
        super.giveBack(bytes)
    }

    override suspend fun next(deadline: Duration): Any {
        if (file !is EndsStreams) return chunk()
        if (holds == Holds.Nothing) {
            file.streams.began(reader)
            holds = Holds.Chunks
        }
        // Asked for more with a chunk still out: the reads join the two in a buffer of their own, whose end is not seen here.
        if (out > 0) holds = Holds.More
        val got = chunk()
        if (got is ReadBuffer) {
            out++
        } else if (got is End && holds == Holds.Chunks) {
            holds = Holds.Nothing
            file.streams.left(reader)
        }
        return got
    }

    private suspend fun chunk(): Any {
        if (left <= 0) return End.PeerFinished
        reach.look()
        val want = minOf(left, grown).toInt()
        val chunk =
            file.readChunk(at, want, memory).fold({ it }, {
                if (it === FileFailure.EndOfFile) left = 0
                return when (it) {
                    FileFailure.EndOfFile -> reach.endAt(at)
                    FileFailure.Closed -> End.WeClosed(EndCode.None)
                    // The file's own failure ends the stream as a lost link: it stays the cause, and its kind is the cause's.
                    else -> End.Lost(FileLoss.ReadFailed, LossCause.Failed(it))
                }
            })
        val got = chunk.remaining()
        at += got.bytes
        left -= got
        if (got == want) {
            grown = minOf(grown * 2, MaxReadChunk.inWholeBytes)
            reach.isFurther()
        }
        return chunk
    }
}

/**
 * How far a stream over [file] will come, so that a file somebody cuts meanwhile is told from one that ends. The size is asked for once, and
 * only when a chunk came back full: what fits one chunk is whole when it is read.
 */
internal class Reach(
    val file: ReadScope,
    start: FilePosition,
    private val extent: Extent,
) {
    private sealed interface Known {
        object NotNeeded : Known

        object Wanted : Known

        class Until(
            val end: FilePosition,
        ) : Known
    }

    private val from = start
    private var known: Known = Known.NotNeeded

    /** A chunk came back full, so there is more. */
    fun isFurther() {
        if (known === Known.NotNeeded) known = Known.Wanted
    }

    /** Before a read: asks how far the file goes, when that is to be known. A file that cannot say it now is read as it is. */
    suspend fun look() {
        if (known !== Known.Wanted) return
        val size = file.size().fold({ it }, { return })
        val end = FilePosition.endOf(size)
        val asked = extent
        // By difference: a range may be larger than any place in a file.
        val isShorter = asked is Extent.Bytes && asked.count.inWholeBytes < end.fromStart - from.fromStart
        known = Known.Until(if (isShorter) from + (asked as Extent.Bytes).count else end)
    }

    /** What the end of the file at [at] means: the stream's own end, or that the file was cut. */
    fun endAt(at: FilePosition): End {
        val until = known
        return if (until is Known.Until && at < until.end) End.Lost(FileLoss.CutShort) else End.PeerFinished
    }
}

/**
 * Reads up to [length] bytes at [at] and lends them to [block] in place, as `read` lends a stream's: valid while [block]
 * runs. At or past the end there is nothing to lend, and the answer is [FileFailure.EndOfFile]. [length] must fit an Int.
 *
 * The bytes are read into a chunk of [memory] (the file system's, when none is named), given back when [block] ends: with a pool, as the default is, no memory is made for a
 * read once the pool is warm.
 */
@ExperimentalIoApi
suspend inline fun <R> ReadScope.read(
    at: FilePosition,
    length: ByteCount,
    memory: BufferFactory = bufferFactory,
    block: Lent.() -> R,
): Outcome<R, FileNotRead> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val want = length.toIntOrThrow()
    val chunk = LentChunks.take(want, memory)
    try {
        // The suspension is in a function of its own that answers `Any`: an inline body that folds a suspend call's value-class
        // answer with a non-local return is mis-compiled when it is inlined into another module and the call really switches
        // threads (Kotlin 2.4.21 and 2.5.0: the resumed answer is read back as an Outcome inside an Outcome). The answer here is a
        // failure or nothing, and the position says whether bytes came (none: the end).
        val read = readOrFailure(at, chunk)
        if (read is FileNotRead) return Outcome.failed(read)
        if (chunk.position() == 0) return Outcome.failed(FileFailure.EndOfFile)
        chunk.resetForRead()
        val lease = Leases.lend(chunk, Leases.stripe())
        try {
            return Outcome.ok(Lent(lease).block())
        } finally {
            Leases.end(lease)
        }
    } finally {
        LentChunks.giveBack(chunk, memory)
    }
}

/**
 * The chunks positioned reads lend from: each read's own, from the factory it was given and back to it. A read owns its chunk from the take to
 * the give-back, and nobody sees it but through the lease, so a pool gives it without the handle it makes for a buffer that travels.
 */
@PublishedApi
@OptIn(RawPoolApi::class)
internal object LentChunks {
    /** A chunk with room for [length] bytes, empty and ready to be written. */
    fun take(
        length: Int,
        memory: BufferFactory,
    ): PlatformBuffer {
        val chunk = if (memory is BufferPool) memory.acquireRaw(length.bytes) else memory.allocate(length.bytes)
        // A pool answers at least its own size.
        chunk.setLimit(length)
        return chunk
    }

    fun giveBack(
        chunk: PlatformBuffer,
        memory: BufferFactory,
    ) = if (memory is BufferPool) memory.releaseRaw(chunk) else chunk.freeIfNeeded()
}

/** Reads into [into] at [at]: [ReadDone] when it read (see its position) or reached the end (position unmoved), else the [FileNotRead]. */
@PublishedApi
internal suspend fun ReadScope.readOrFailure(
    at: FilePosition,
    into: WriteBuffer,
): Any = read(at, into).fold({ ReadDone }, { it })

/** The answer of a read that did not fail. */
@PublishedApi
internal object ReadDone

/** The chunk at [at] read the plain way: allocated from [memory], filled by one positioned read, ready to read. */
@PublishedApi
internal suspend fun plainChunk(
    scope: ReadScope,
    at: FilePosition,
    want: Int,
    memory: BufferFactory,
): Outcome<PlatformBuffer, FileNotRead> {
    val chunk = memory.allocate(want.bytes)
    // A pool answers at least its own size: the read is bounded by what was asked, not by what the buffer could hold.
    chunk.setLimit(want)
    val read =
        try {
            readFilled(scope, at, chunk)
        } catch (e: Throwable) {
            // Cancelled, and the read is over: nobody else has the chunk.
            chunk.freeIfNeeded()
            throw e
        }
    if (read is FileNotRead) {
        chunk.freeIfNeeded()
        return Outcome.failed(read)
    }
    if (chunk.position() == 0) {
        chunk.freeIfNeeded()
        return Outcome.failed(FileFailure.EndOfFile)
    }
    chunk.resetForRead()
    return Outcome.ok(chunk)
}

private suspend fun readFilled(
    scope: ReadScope,
    at: FilePosition,
    into: PlatformBuffer,
): Any = scope.read(at, into).fold({ ReadDone }, { it })
