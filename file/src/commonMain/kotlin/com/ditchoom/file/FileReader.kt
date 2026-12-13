@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/** How much of a file one read of a [FileReader] asks for. */
private val ReadChunk: ByteCount = 64.KiB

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
    length: ByteCount,
) : ByteIn {
    private val chunks = FileChunks(file, from, length)

    override val readPolicy: Deadline = Deadline.UntilClosed

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(chunks)

    /** Where the next chunk will be read from: after everything the verbs have taken from the file, and the bytes they hold. */
    val position: FilePosition get() = chunks.at
}

/** The stream of [file] from [from], at most [length] bytes of it. */
@ExperimentalIoApi
fun ReadScope.reader(
    from: FilePosition = FilePosition.Start,
    length: ByteCount = ByteCount.MAX,
): FileReader = FileReader(this, from, length)

/** The chunks of a file range, one read each. */
internal class FileChunks(
    private val file: ReadScope,
    start: FilePosition,
    length: ByteCount,
) : ChunkReads {
    var at: FilePosition = start
        private set
    private var left: Long = length.inWholeBytes

    override suspend fun next(deadline: Duration): Outcome<ReadBuffer> {
        if (left <= 0) return Outcome.failed(End.PeerFinished)
        val chunk = BufferFactory.Default.allocate(minOf(left, ReadChunk.inWholeBytes).toInt().bytes)
        val read = file.read(at, chunk)
        val got =
            read.fold({ it }, {
                chunk.freeIfNeeded()
                return Outcome.failed(it)
            })
        if (got.isEnd) {
            chunk.freeIfNeeded()
            left = 0
            return Outcome.failed(End.PeerFinished)
        }
        chunk.resetForRead()
        at += got.count.bytes
        left -= got.count
        return Outcome.ok(chunk)
    }
}

/**
 * Reads up to [length] bytes at [at] and lends them to [block] in place, as `read` lends a stream's: valid while [block]
 * runs. At or past the end there is nothing to lend, and the answer is [End.PeerFinished]. [length] must fit an Int.
 */
@ExperimentalIoApi
suspend fun <R> ReadScope.read(
    at: FilePosition,
    length: ByteCount,
    block: (Lent) -> R,
): Outcome<R> {
    val chunk = BufferFactory.Default.allocate(length.toIntOrThrow().bytes)
    try {
        val got = read(at, chunk).fold({ it }, { return Outcome.failed(it) })
        if (got.isEnd) return Outcome.failed(End.PeerFinished)
        chunk.resetForRead()
        val lease = Leases.lend(chunk, Leases.stripe())
        try {
            return Outcome.ok(block(Lent(lease)))
        } finally {
            Leases.end(lease)
        }
    } finally {
        chunk.freeIfNeeded()
    }
}
