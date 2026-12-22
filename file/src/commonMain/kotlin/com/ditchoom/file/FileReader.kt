@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlin.contracts.ExperimentalContracts::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
 * range its reads answer [End.PeerFinished], as a socket's do at a FIN. A file never makes a read wait: [readPolicy]
 * does not bound a disk.
 */
@ExperimentalIoApi
class FileReader internal constructor(
    file: ReadScope,
    from: FilePosition,
    extent: Extent,
    memory: BufferFactory,
) : ByteIn {
    private val chunks = FileChunks(file, from, extent, memory)

    override val readPolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(chunks, memory = memory)

    /** Where the next chunk will be read from: after everything the verbs have taken from the file, and the bytes they hold. */
    val position: FilePosition get() = chunks.at
}

/**
 * The stream of the file from [from], as far as [extent]. It is good for the scope's block: after it the stream ends as
 * [End.WeClosed], as a socket's does after its own close.
 *
 * Memory: a chunk is 64 KiB, growing to 1 MiB while reads come back full, taken from [memory] and the caller's to free. Where
 * the engine reads ahead (the JVM's, after two reads in sequence) an open file being streamed holds one chunk more: the one
 * read ahead, given back if it is not asked for by the time the scope closes. POSIX and Node read one chunk at a time.
 */
@ExperimentalIoApi
fun ReadScope.reader(
    from: FilePosition = FilePosition.Start,
    extent: Extent = Extent.ToEnd,
    memory: BufferFactory = BufferPool.io,
): FileReader = FileReader(this, from, extent, memory)

/** The chunks of a file range, one read each. */
internal class FileChunks(
    private val file: ReadScope,
    start: FilePosition,
    extent: Extent,
    private val memory: BufferFactory,
) : ChunkReads {
    var at: FilePosition = start
        private set
    private var left: Long = if (extent is Extent.Bytes) extent.count.inWholeBytes else Long.MAX_VALUE

    // Every read is a hop to the file lane, so a stream that keeps going reads bigger chunks: 64 KiB, doubling to 1 MiB while the
    // reads come back full. The chunk is taken from the injected factory per read and handed on to the caller, as before.
    private var grown: Long = ReadChunk.inWholeBytes

    override suspend fun next(deadline: Duration): Any {
        if (left <= 0) return End.PeerFinished
        val want = minOf(left, grown).toInt()
        val chunk =
            file.readChunk(at, want, memory).fold({ it }, {
                if (it === End.PeerFinished) left = 0
                return if (it === FileFailure.Closed) End.WeClosed(EndCode.None) else it
            })
        val got = chunk.remaining()
        at += got.bytes
        left -= got
        if (got == want) grown = minOf(grown * 2, MaxReadChunk.inWholeBytes)
        return chunk
    }
}

/**
 * Reads up to [length] bytes at [at] and lends them to [block] in place, as `read` lends a stream's: valid while [block]
 * runs. At or past the end there is nothing to lend, and the answer is [End.PeerFinished]. [length] must fit an Int.
 *
 * The bytes are read into a chunk that is reused from one call to the next, so a read of up to 64 KiB allocates
 * nothing once the first has run; a longer one gets a chunk of its own, freed when [block] ends.
 */
@ExperimentalIoApi
suspend inline fun <R> ReadScope.read(
    at: FilePosition,
    length: ByteCount,
    memory: BufferFactory = BufferPool.io,
    block: Lent.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val want = length.toIntOrThrow()
    val chunk = ScratchChunks.take(want, memory)
    try {
        // The suspension is in a function of its own that answers `Any`: an inline body that folds a suspend call's value-class
        // answer with a non-local return is mis-compiled when it is inlined into another module and the call really switches
        // threads (Kotlin 2.4.21 and 2.5.0: the resumed answer is read back as an Outcome inside an Outcome). The answer here is a
        // failure or nothing, and the position says whether bytes came (none: the end).
        val read = readOrFailure(at, chunk)
        if (read is Failure) return Outcome.failed(read)
        if (chunk.position() == 0) return Outcome.failed(End.PeerFinished)
        chunk.resetForRead()
        val lease = Leases.lend(chunk, Leases.stripe())
        try {
            return Outcome.ok(Lent(lease).block())
        } finally {
            Leases.end(lease)
        }
    } finally {
        ScratchChunks.giveBack(chunk)
    }
}

/** Reads into [into] at [at]: [ReadDone] when it read (see its position) or reached the end (position unmoved), else the [Failure]. */
@PublishedApi
internal suspend fun ReadScope.readOrFailure(
    at: FilePosition,
    into: WriteBuffer,
): Any = read(at, into).fold({ ReadDone }, { it })

/** The answer of a read that did not fail. */
@PublishedApi
internal object ReadDone

/**
 * The one chunk a positioned read lends from, kept between reads. A read takes it (leaving the slot empty), so two reads at
 * once never share one: the second allocates its own, and whichever is given back last is the one kept.
 */
private const val SCRATCH_BYTES = 64 * 1024

@PublishedApi
@OptIn(ExperimentalAtomicApi::class)
internal object ScratchChunks {
    private val slot = AtomicReference<PlatformBuffer?>(null)

    /** A chunk with room for [length] bytes, empty and ready to be written. */
    fun take(
        length: Int,
        memory: BufferFactory,
    ): PlatformBuffer {
        val reusable = length <= SCRATCH_BYTES
        val chunk =
            (if (reusable) slot.exchange(null) else null) ?: (if (reusable) resident(memory) else memory).allocate(
                (if (reusable) SCRATCH_BYTES else length).bytes,
            )
        chunk.resetForWrite()
        chunk.setLimit(length)
        return chunk
    }

    /**
     * Where the kept chunk comes from. A pool's run that is never given back holds the whole slab it came from for good (a
     * megabyte for these 64 KiB of the shared pool) and keeps the pool from ever shrinking past it, so the chunk that outlives
     * its read is never a pool's; any other [memory] is the caller's own. Native memory, as the shared pool's is: on Linux
     * native the default factory answers a heap array, which the system cannot read a file into.
     */
    private fun resident(memory: BufferFactory): BufferFactory = if (memory is BufferPool) BufferFactory.deterministic() else memory

    /** Keeps [chunk] for the next read if it is the reusable size and none is kept; frees it otherwise. */
    fun giveBack(chunk: PlatformBuffer) {
        if (chunk.capacity != SCRATCH_BYTES || !slot.compareAndSet(null, chunk)) chunk.freeIfNeeded()
    }
}

/** The chunk at [at] read the plain way: allocated from [memory], filled by one positioned read, ready to read. */
@PublishedApi
internal suspend fun plainChunk(
    scope: ReadScope,
    at: FilePosition,
    want: Int,
    memory: BufferFactory,
): Outcome<PlatformBuffer> {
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
    if (read is Failure) {
        chunk.freeIfNeeded()
        return Outcome.failed(read)
    }
    if (chunk.position() == 0) {
        chunk.freeIfNeeded()
        return Outcome.failed(End.PeerFinished)
    }
    chunk.resetForRead()
    return Outcome.ok(chunk)
}

private suspend fun readFilled(
    scope: ReadScope,
    at: FilePosition,
    into: PlatformBuffer,
): Any = scope.read(at, into).fold({ ReadDone }, { it })
