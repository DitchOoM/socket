package com.ditchoom.onebrc.over

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.text.readFixedDecimalTenths
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.ReadScope
import com.ditchoom.file.System
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.onebrc.MappedFile
import com.ditchoom.onebrc.StationTable
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.concurrent.atomics.AtomicLong

/** How far a line is taken: what each step adds is the time of the step. */
enum class Upto {
    /** The bytes are in the worker's memory; a mapping has read nothing yet, its pages come when a later step touches them. */
    Read,

    /** The `;` and the end of each line are found. */
    Lines,

    /** The temperature is a number. */
    Numbers,

    /** It is in its station's row. */
    Table,
}

/** Where a worker gets a piece of the file from. */
interface Pieces {
    /** Runs [use] with [count] bytes at [at], or as many as there are, ready to be read. */
    suspend fun <R> lend(
        at: Long,
        count: Int,
        use: (PlatformBuffer) -> R,
    ): R
}

/** Positioned reads of `:file` into one buffer of the worker's own. */
class ReadPieces(
    private val file: ReadScope,
    most: Int,
    from: BufferFactory,
) : Pieces {
    private val memory = from.allocate(most.bytes)

    override suspend fun <R> lend(
        at: Long,
        count: Int,
        use: (PlatformBuffer) -> R,
    ): R {
        memory.position(0)
        memory.setLimit(count)
        while (memory.hasRemaining()) {
            val got = file.read(FilePosition.Start + (at + memory.position()).bytes, memory).fold({ it }, { error("$it") })
            if (got.isEnd) break
        }
        memory.resetForRead()
        return use(memory)
    }

    fun close() = memory.freeNativeMemory()
}

/** The same pieces out of buffer's mapping. */
class MappedPieces(
    private val file: MappedFile,
) : Pieces {
    override suspend fun <R> lend(
        at: Long,
        count: Int,
        use: (PlatformBuffer) -> R,
    ): R {
        val region = file.region(at, minOf(count.toLong(), file.size - at).toInt())
        try {
            return use(region)
        } finally {
            region.freeNativeMemory()
        }
    }
}

/** The mapping's pieces, each copied into one buffer of the worker's own: a read without the system call. */
class CopiedPieces(
    private val file: MappedFile,
    most: Int,
) : Pieces {
    private val memory = BufferFactory.Default.allocate(most.bytes)

    override suspend fun <R> lend(
        at: Long,
        count: Int,
        use: (PlatformBuffer) -> R,
    ): R {
        val region = file.region(at, minOf(count.toLong(), file.size - at).toInt())
        memory.position(0)
        memory.setLimit(memory.capacity)
        memory.write(region)
        region.freeNativeMemory()
        memory.resetForRead()
        return use(memory)
    }

    fun close() = memory.freeNativeMemory()
}

/** No line of the challenge is longer: a name of 100 bytes, the `;`, a number of five and the end. */
internal const val LONGEST = 107

/**
 * The solver's own work on each line ([StationTable] and buffer's scans, as its `aggregateChunk` uses them), on small pieces that a free
 * worker takes, each from where the pieces come from. Answers what the solver prints, or the lines seen when it stops before the table.
 */
suspend fun solve(
    size: Long,
    workers: Int,
    piece: Int,
    upto: Upto,
    pieces: () -> Pieces,
    done: (Pieces) -> Unit,
): String {
    val next = AtomicLong(0L)
    val factory = BufferFactory.deterministic()
    val answers =
        coroutineScope {
            List(workers) {
                async(Dispatchers.Default) {
                    val table = StationTable(factory)
                    val mine = pieces()
                    var lines = 0L
                    while (true) {
                        val from = next.fetchAndAdd(piece.toLong())
                        if (from >= size) break
                        val early = if (from == 0L) 0 else 1
                        // The byte before, to see whether a line begins here, and the rest of the last line that begins here.
                        lines += mine.lend(from - early, piece + early + LONGEST) { linesOf(it, early, piece, upto, table) }
                    }
                    done(mine)
                    table to lines
                }
            }.awaitAll()
        }
    val merged = StationTable(factory)
    for ((table, _) in answers) {
        merged.mergeFrom(table)
        table.close()
    }
    val answer = if (upto == Upto.Table) merged.formatOutput() else "${answers.sumOf { it.second }}"
    merged.close()
    return answer
}

/** The lines that begin in the [piece] bytes after the first [early]. */
private fun linesOf(
    bytes: PlatformBuffer,
    early: Int,
    piece: Int,
    upto: Upto,
    table: StationTable,
): Long {
    if (upto == Upto.Read) return 0
    val limit = bytes.limit()
    var at = 0
    if (early > 0) {
        bytes.position(0)
        at = bytes.indexOf(NEWLINE) + 1
    }
    val until = minOf(early + piece, limit)
    var lines = 0L
    var sum = 0
    while (at < until) {
        bytes.position(at)
        val semicolon = at + bytes.indexOf(SEMICOLON)
        bytes.position(semicolon + 1)
        val end = semicolon + 1 + bytes.indexOf(NEWLINE)
        if (upto >= Upto.Numbers) {
            val tenths = bytes.readFixedDecimalTenths(semicolon + 1, end - semicolon - 1)
            if (upto == Upto.Table) table.merge(bytes, at, semicolon - at, tenths) else sum += tenths
        }
        at = end + 1
        lines++
    }
    if (upto == Upto.Numbers) checksum = sum
    return lines
}

/** Written once a piece, so that no compiler leaves out numbers nobody asks for; what is in it means nothing. */
private var checksum = 0

/** Solves the file at [path] with positioned reads. */
suspend fun overReads(
    path: String,
    workers: Int,
    piece: Int,
    upto: Upto,
    memory: BufferFactory = BufferFactory.Default,
): String =
    FileSystem.System
        .read(FilePath.of(path).fold({ it }, { error("$it") })) {
            val size = size().fold({ it.inWholeBytes }, { return@read Outcome.failed(it) })
            Outcome.ok(solve(size, workers, piece, upto, { ReadPieces(this, piece + 1 + LONGEST, memory) }, { (it as ReadPieces).close() }))
        }.fold({ it }, { error("$it") })

private const val SEMICOLON = ';'.code.toByte()
private const val NEWLINE = '\n'.code.toByte()
