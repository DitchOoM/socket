@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.pathOf
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.system.measureNanoTime

/**
 * The file read path's cost, not a test: a `main` run by hand on the jvmTest classpath (`FileReadBenchKt [rounds]`). One file of
 * 64 MiB on `FakeFileSystem` is read to its end `rounds` times through `reader().readEach`; prints `RESULT MiB/s=... allocB/MiB=...`
 * (whole-thread allocation per MiB read) per round. The chunks are what `FileChunks` takes from its memory.
 *
 * Why it lives here: `:file` has no benchmark source set, and the module's `FakeFileSystem` and the `InternalIoApi` reader it
 * measures are on the jvmTest classpath only. It is not picked up by `jvmTest` (a `main`, no `@Test`). To run it, print the
 * classpath with a one-off Gradle task or IDE run configuration for `:file` jvmTest and start
 * `java -cp <jvmTest runtime classpath> com.ditchoom.file.FileReadBenchKt 8`; compare old and new commits on the same machine.
 */
fun main(args: Array<String>) {
    val rounds = args.getOrElse(0) { "8" }.toInt()
    val size = 64.MiB.inWholeBytes.toInt()
    val fake = FakeFileSystem()
    val content = BufferFactory.managed().allocate(64.MiB)
    repeat(size / 8) { content.writeLong(it.toLong()) }
    content.resetForRead()
    fake.put(pathOf("/big"), content)
    val path = FilePath.of("/big").fold({ it }, { error("$it") })
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().id
    repeat(rounds + 3) { round ->
        val before = threads.getThreadAllocatedBytes(id)
        var total = 0L
        val nanos =
            measureNanoTime {
                runBlocking {
                    fake.system.read(path) {
                        reader().readEach {
                            total += remaining
                            skip()
                        }
                        Outcome.ok(Unit)
                    }
                }
            }
        val alloc = threads.getThreadAllocatedBytes(id) - before
        if (round >= 3) {
            println(
                "RESULT round=${round - 2} MiB/s=${"%.0f".format(
                    total / 1048576.0 / (nanos / 1e9),
                )} allocB/MiB=${alloc / (total / 1048576)} read=$total",
            )
        }
    }
}
