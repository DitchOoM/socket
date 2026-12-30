package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * What one append of 300 bytes costs at each [Durability], and one sync of a directory after a file was made in it: a measurement run by
 * hand (`FILE_BENCH_DIR=<a directory on the disk to measure>` for the platform's bench test), not a test. The time is the caller's:
 * from the call to its answer, the hop to the file lane included.
 */
internal suspend fun appendBench(
    platform: String,
    dir: FilePath,
) {
    val fs = FileSystem.System
    val log = dir.resolve("append-bench.log").fold({ it }, { error("$it") })
    val whole = record(300)
    val parts = listOf(record(12), record(270), record(10), record(8))
    fs
        .append(log) {
            for (round in 0 until 3) {
                for (durability in Durability.entries) {
                    val count = if (durability == Durability.InSystem) 20_000 else 600
                    report("$platform append 300 B       $durability", round, count) {
                        whole.position(0)
                        append(whole, durability).fold({ }, { error("$it") })
                    }
                    report("$platform append 4 parts     $durability", round, count) {
                        for (part in parts) part.position(0)
                        append(parts, durability).fold({ }, { error("$it") })
                    }
                }
            }
            Outcome.Ok
        }.fold({ }, { error("$it") })
    for (round in 0 until 3) {
        for (durability in listOf(Durability.Ordered, Durability.OnDisk)) {
            var made = 0
            report("$platform create+dir sync    $durability", round, 200) {
                val name = dir.resolve("made-$round-$durability-${made++}").fold({ it }, { error("$it") })
                fs.append(name, Create.New) { Outcome.Ok }.fold({ }, { error("$it") })
                fs.syncDirectory(dir, durability).fold({ }, { error("$it") })
            }
        }
    }
    (parts + whole).forEach { it.freeIfNeeded() }
}

private fun record(size: Int): PlatformBuffer {
    val buffer = BufferFactory.Default.allocate(size.bytes)
    repeat(size) { buffer.writeByte(7) }
    buffer.resetForRead()
    return buffer
}

private inline fun report(
    name: String,
    round: Int,
    count: Int,
    op: () -> Unit,
) {
    val times = ArrayList<Duration>(count)
    repeat(count) {
        val start = TimeSource.Monotonic.markNow()
        op()
        times += start.elapsedNow()
    }
    times.sort()
    println("BENCH $name round $round: median ${times[count / 2]}  p99 ${times[count * 99 / 100]}  max ${times.last()}")
}
