@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.system.measureNanoTime

/**
 * A/B of the file engine against what applications use, not a test: a `main` run by hand on the jvmTest classpath
 * (`engineBench [rounds]`, or `FILE_BENCH=1 ./gradlew :file:jvmTest --tests '*FileEngineBenchRun*'`). For each size (a 4 KiB file,
 * a 64 KiB file, a 100 MB file) one op reads the whole file. It prints per variant the median MiB/s over the rounds, the
 * microseconds an op takes and the bytes allocated per op on this thread. Rounds interleave the variants so a busy machine
 * hits all alike; the spread is printed, not hidden.
 *
 * - `plain`: FileChannel.read into one direct buffer on the caller's thread (blocks it).
 * - `ioWhole`: withContext(Dispatchers.IO) around the whole op, one thread hop an op: how an application does it.
 * - `ioPerRead`: withContext(Dispatchers.IO) around every read, one hop a read.
 * - `engineStream`: `FileSystem.System.read { reader().readEach { } }`, every read is a hop on the engine's lane.
 * - `engineLent`: the lent positioned read, one hop a read; a file of one chunk is one read an op.
 */
fun engineBench(args: Array<String>) {
    val rounds = args.getOrElse(0) { "7" }.toInt()
    val dir = Files.createTempDirectory("file-bench")
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().id

    fun fill(
        name: String,
        size: Long,
    ) = dir.resolve(name).also { f ->
        FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
            val chunk = ByteBuffer.allocateDirect(1 shl 20)
            var left = size
            while (left > 0) {
                chunk.clear()
                chunk.limit(minOf(left, chunk.capacity().toLong()).toInt())
                left -= ch.write(chunk)
            }
        }
    }
    for ((name, size) in listOf("4KiB" to 4096L, "64KiB" to 65536L, "100MB" to 100_000_000L)) {
        val file = fill(name, size)
        val ops = if (size >= 10_000_000) 3 else 3000
        val direct = ByteBuffer.allocateDirect(1 shl 20)
        val fsPath = FilePath.of(file.toString()).fold({ it }, { error("$it") })
        val limit = minOf(size, 1L shl 20).toInt()

        fun readAll(ch: FileChannel) {
            var pos = 0L
            while (pos < size) {
                direct.clear()
                direct.limit(limit)
                val n = ch.read(direct, pos)
                if (n <= 0) break
                pos += n
            }
        }
        val variants = LinkedHashMap<String, () -> Unit>()
        variants["plain"] = { FileChannel.open(file, StandardOpenOption.READ).use { ch -> repeat(ops) { readAll(ch) } } }
        variants["ioWhole"] = {
            runBlocking {
                FileChannel.open(file, StandardOpenOption.READ).use { ch -> repeat(ops) { withContext(Dispatchers.IO) { readAll(ch) } } }
            }
        }
        variants["ioPerRead"] = {
            runBlocking {
                FileChannel.open(file, StandardOpenOption.READ).use { ch ->
                    repeat(ops) {
                        var pos = 0L
                        while (pos < size) {
                            val n =
                                withContext(Dispatchers.IO) {
                                    direct.clear()
                                    direct.limit(limit)
                                    ch.read(direct, pos)
                                }
                            if (n <= 0) break
                            pos += n
                        }
                    }
                }
            }
        }
        variants["engineStream"] = {
            runBlocking {
                FileSystem.System.read(fsPath) {
                    repeat(ops) { reader().readEach { skip() } }
                    Outcome.Ok
                }
            }
        }
        if (size <= 65536) {
            variants["engineLent"] = {
                runBlocking {
                    FileSystem.System.read(fsPath) {
                        repeat(ops) { read(FilePosition.Start, size.bytes) { skip() } }
                        Outcome.Ok
                    }
                }
            }
        }
        val rates = variants.keys.associateWith { ArrayList<Double>() }
        val allocs = HashMap<String, Long>()
        repeat(rounds + 2) { round ->
            for ((v, run) in variants) {
                val before = threads.getThreadAllocatedBytes(id)
                val nanos = measureNanoTime { run() }
                if (round >= 2) {
                    rates.getValue(v) += size * ops / 1048576.0 / (nanos / 1e9)
                    allocs[v] = (threads.getThreadAllocatedBytes(id) - before) / ops
                }
            }
        }
        for ((v, r) in rates) {
            val med = r.sorted()[r.size / 2]
            val us = size / 1048576.0 / med * 1e6
            println(
                "RESULT %-6s %-12s med %9.0f MiB/s  (min %.0f max %.0f)  %9.1f us/op  alloc %d B/op".format(
                    name,
                    v,
                    med,
                    r.min(),
                    r.max(),
                    us,
                    allocs[v],
                ),
            )
        }
    }
}

/** Runs the A/B above when `FILE_BENCH` is set in the environment; otherwise it is not a test. */
class FileEngineBenchRun {
    @kotlin.test.Test
    fun run() {
        if (System.getenv("FILE_BENCH") == null) return
        engineBench(arrayOf("7"))
    }
}
