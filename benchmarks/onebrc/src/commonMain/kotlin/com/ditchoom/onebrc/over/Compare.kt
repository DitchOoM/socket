package com.ditchoom.onebrc.over

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.file.FileSystem
import com.ditchoom.file.Missing
import com.ditchoom.file.System
import com.ditchoom.file.path.FilePath
import com.ditchoom.onebrc.OneBrc
import com.ditchoom.onebrc.defaultParallelism
import com.ditchoom.onebrc.generateDataset
import com.ditchoom.onebrc.openMappedFile
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import kotlin.time.TimeSource

/** CPU time of this process, user and system, all threads. */
internal expect fun cpuTime(): Duration

/** Puts the pages of the file at [path] out of the system's cache. */
internal expect fun forget(path: String)

/** One way through the file. */
private class Way(
    val name: String,
    val run: suspend () -> String,
)

/**
 * `rows=<count> dir=<scratch directory> [file=<existing>] [rounds=5] [workers=<cores>] [piece=<bytes>] [only=<part of a way's name>] [cold]`
 *
 * Makes the data with a fixed seed in `dir`, solves it every way in turn, and prints each way's median time and CPU. Every way that solves
 * it must answer the same as the solver over its mapping, or the program stops. The data is deleted, unless it was there before.
 * `cold` puts it out of the page cache before each run (native only).
 */
internal fun compare(args: Array<String>) =
    runBlocking {
        fun arg(name: String) = args.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
        val rows = (arg("rows") ?: "10000000").toLong()
        val given = arg("file")
        val path = given ?: "${arg("dir") ?: error("dir= or file= is needed")}/measurements-$rows.txt"
        val workers = arg("workers")?.toInt() ?: defaultParallelism()
        val piece = arg("piece")?.toInt() ?: ((1 shl 20) - 128)
        val rounds = arg("rounds")?.toInt() ?: 5
        if (given == null) generateDataset(path, rows, seed = 1)
        try {
            val expected = OneBrc.solveFile(path, workers)
            val file = FilePath.of(path).fold({ it }, { error("$it") })
            val ways =
                listOf(Way("mapping, solver as it is") { OneBrc.solveFile(path, workers) }) +
                    Upto.entries.map { upto -> Way("mapping, pieces, $upto") { overMapping(path, workers, piece, upto) } } +
                    Upto.entries.map { upto -> Way(":file reads, pieces, $upto") { overReads(path, workers, piece, upto) } } +
                    Way(
                        ":file reads into deterministic memory",
                    ) { overReads(path, workers, piece, Upto.Table, BufferFactory.deterministic()) } +
                    Way(":file reads into heap memory") { overReads(path, workers, piece, Upto.Table, BufferFactory.managed()) } +
                    Way("mapping, copied") { overCopies(path, workers, piece) } +
                    Way(":file, the easy program") { easy(file, workers) }
            val chosen = ways.filter { arg("only").orEmpty().replace('_', ' ') in it.name }
            val took = chosen.associateWith { ArrayList<Pair<Duration, Duration>>() }
            repeat(rounds + 1) { round ->
                for (way in chosen.drop(round % chosen.size) + chosen.take(round % chosen.size)) {
                    if ("cold" in args) forget(path)
                    val cpu = cpuTime()
                    val start = TimeSource.Monotonic.markNow()
                    val answer = way.run()
                    val wall = start.elapsedNow()
                    if (answer.startsWith("{")) check(answer == expected) { "${way.name} answers something else" }
                    // The first round warms up.
                    if (round > 0) took.getValue(way) += wall to cpuTime() - cpu
                }
            }
            println("$workers workers, pieces of $piece bytes, $rounds rounds; median [least..most]")
            for ((way, all) in took) {
                val wall = all.map { it.first }.sorted()
                val cpu = all.map { it.second }.sorted()
                val median = wall[wall.size / 2]
                println(
                    "${way.name.padEnd(
                        28,
                    )} ${median.inWholeMilliseconds} ms [${wall.first().inWholeMilliseconds}..${wall.last().inWholeMilliseconds}]" +
                        "  CPU ${cpu[cpu.size / 2].inWholeMilliseconds} ms  ${(
                            rows / 1e3 /
                                maxOf(
                                    median.inWholeMilliseconds,
                                    1,
                                )
                        ).toLong()} M rows/s",
                )
            }
        } finally {
            if (given == null) FileSystem.System.delete(FilePath.of(path).fold({ it }, { error("$it") }), Missing.Ignore).fold({ }, { })
        }
    }

private suspend fun overMapping(
    path: String,
    workers: Int,
    piece: Int,
    upto: Upto,
): String {
    val file = openMappedFile(path)
    try {
        return solve(file.size, workers, piece, upto, { MappedPieces(file) }, { })
    } finally {
        file.close()
    }
}

private suspend fun overCopies(
    path: String,
    workers: Int,
    piece: Int,
): String {
    val file = openMappedFile(path)
    try {
        return solve(file.size, workers, piece, Upto.Table, { CopiedPieces(file, piece + 1 + LONGEST) }, { (it as CopiedPieces).close() })
    } finally {
        file.close()
    }
}

/** The easy program's answer, written as the challenge asks. */
private suspend fun easy(
    path: FilePath,
    parts: Int,
): String =
    stations(FileSystem.System, path, parts)
        .fold({ it }, { error("$it") })
        .entries
        .sortedBy { it.key }
        .joinToString(", ", "{", "}") { (name, seen) ->
            "$name=${tenths(seen.min.toLong())}/${tenths(mean(seen))}/${tenths(seen.max.toLong())}"
        }

private fun mean(seen: Seen): Long = kotlin.math.floor(seen.sum.toDouble() / seen.count + 0.5).toLong()

private fun tenths(value: Long): String {
    val size = kotlin.math.abs(value)
    return "${if (value < 0) "-" else ""}${size / 10}.${size % 10}"
}
