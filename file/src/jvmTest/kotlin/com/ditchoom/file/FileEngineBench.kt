@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.system.measureNanoTime

/**
 * A/B of the file engine against the platform's plain way, not a test: a `main` run by hand on the jvmTest classpath
 * (`engineBench [rounds]`, or `FILE_BENCH=1 ./gradlew :file:jvmTest --tests '*FileEngineBenchRun*'`). For each size (one 4 KiB read, one 64 KiB read, a whole 100 MB file) it prints per round
 * MiB/s and bytes allocated per op on this thread for: `plain` (FileChannel.read into one direct ByteBuffer, on the caller's
 * thread, blocking) and `engine` (`FileSystem.System`, off-thread on the lane). Rounds alternate plain/engine so a busy
 * machine hits both alike; the spread is printed, not hidden.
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
    val files = listOf("4KiB" to 4096L, "64KiB" to 65536L, "100MB" to 100_000_000L).map { (n, s) -> Triple(n, s, fill(n, s)) }
    for ((name, size, file) in files) {
        val opsPerRound = if (size >= 10_000_000) 1 else 20_000
        val direct = ByteBuffer.allocateDirect(1 shl 20)
        val buf = BufferFactory.Default.allocate(64.bytes)
        val fsPath = FilePath.of(file.toString()).fold({ it }, { error("$it") })
        val plainRates = ArrayList<Double>()
        val engineRates = ArrayList<Double>()
        var plainAlloc = 0L
        var engineAlloc = 0L
        repeat(rounds + 2) { round ->
            // plain
            var before = threads.getThreadAllocatedBytes(id)
            var nanos =
                measureNanoTime {
                    FileChannel.open(file, StandardOpenOption.READ).use { ch ->
                        repeat(opsPerRound) {
                            var pos = 0L
                            while (pos < size) {
                                direct.clear()
                                direct.limit(
                                    minOf(size - pos, 1L shl 20).toInt().coerceAtMost(
                                        if (size <=
                                            65536
                                        ) {
                                            size.toInt()
                                        } else {
                                            1 shl 20
                                        },
                                    ),
                                )
                                val n = ch.read(direct, pos)
                                if (n <= 0) break
                                pos += n
                            }
                        }
                    }
                }
            if (round >= 2) {
                plainRates += size * opsPerRound / 1048576.0 / (nanos / 1e9)
                plainAlloc = (threads.getThreadAllocatedBytes(id) - before) / opsPerRound
            }
            // engine
            before = threads.getThreadAllocatedBytes(id)
            nanos =
                measureNanoTime {
                    runBlocking {
                        FileSystem.System.read(fsPath) {
                            repeat(opsPerRound) {
                                reader().readEach { skip() }
                            }
                            Outcome.Ok
                        }
                    }
                }
            if (round >= 2) {
                engineRates += size * opsPerRound / 1048576.0 / (nanos / 1e9)
                engineAlloc = (threads.getThreadAllocatedBytes(id) - before) / opsPerRound
            }
        }

        fun List<Double>.s() = "min=%.0f med=%.0f max=%.0f".format(min(), sorted()[this.size / 2], max())
        println("RESULT $name plain MiB/s ${plainRates.s()} allocB/op=$plainAlloc | engine MiB/s ${engineRates.s()} allocB/op=$engineAlloc")
        buf.let { }
    }
}

/** Runs the A/B above when `FILE_BENCH` is set in the environment; otherwise it is not a test. */
class FileEngineBenchRun {
    @kotlin.test.Test
    fun run() {
        if (System.getenv("FILE_BENCH") == null) return
        engineBench(arrayOf("5"))
    }
}
