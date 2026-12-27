package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException

/** What the cases of [StrictCases] do on the main thread. Each answers null when it went as it should, or what did not. */
internal object StrictCaseBodies {
    private fun path(file: File): FilePath = FilePath.of(file.path).fold({ it }, { error("$it") })

    /** A first read of some other file, off the case's policy: the library, the classes and the lane's threads are there for the case. */
    fun warm(dir: File) {
        val file = File(dir, "warm").also { it.writeText("warm") }
        readAt(file, 0, expected = 4)
    }

    /** Reads 8 bytes at [at] and expects [expected] of them (the file's own size is known by the caller, since asking it here is disk access too). */
    fun readAt(
        file: File,
        at: Long,
        expected: Int = 8,
    ): String? =
        runBlocking {
            FileSystem.System
                .read(path(file)) {
                    val into = BufferFactory.Default.allocate(8.bytes)
                    val got = read(FilePosition.Start + at.bytes, into).fold({ it }, { error("read failed: $it") })
                    if (got.count != expected) error("read $got, wanted $expected bytes")
                    Outcome.Ok
                }.fold({ null }, { "read failed: $it" })
        }

    fun readAtTheEnd(
        file: File,
        end: Long,
    ): String? =
        runBlocking {
            FileSystem.System
                .read(path(file)) {
                    val into = BufferFactory.Default.allocate(8.bytes)
                    val got = read(FilePosition.Start + end.bytes, into).fold({ it }, { error("read failed: $it") })
                    if (!got.isEnd) error("not the end: $got")
                    Outcome.Ok
                }.fold({ null }, { "read failed: $it" })
        }

    /** The scope is closed on the lane while the main thread reads it: every read is bytes or Closed, and the last one out lets go of the file. */
    fun closeWhileReading(file: File): String? =
        runBlocking {
            var problem: String? = null
            FileSystem.System
                .read(path(file)) {
                    val closer = Thread { runBlocking { close().fold({ }, { problem = "close failed: $it" }) } }.apply { isDaemon = true }
                    closer.start()
                    do {
                        val into = BufferFactory.Default.allocate(8.bytes)
                        val answer = read(FilePosition.Start, into)
                        val closed = answer.fold({ false }, { it == FileFailure.Closed })
                        if (!closed && answer.fold({ false }, { true })) problem = "failed with $answer"
                    } while (!closed && problem == null && closer.isAlive)
                    closer.join()
                    Outcome.Ok
                }.fold({ }, { })
            problem
        }

    /**
     * A new file made while this process has no descriptor left for finishing its open: the open fails as a typed answer and the file it made is
     * not left behind, where the next `Create.New` of the name would say it exists.
     */
    fun newFileWithNoDescriptorLeft(file: File): String? {
        val held = ArrayList<java.io.FileInputStream>()
        try {
            // Every descriptor but one: the open's own takes it, and the copy it makes for the channel finds none.
            while (true) {
                try {
                    held += java.io.FileInputStream("/dev/null")
                } catch (_: IOException) {
                    break
                }
            }
            held.removeAt(held.lastIndex).close()
            val answer = runBlocking { FileSystem.System.write(path(file), Create.New) { Outcome.Ok } }
            held.forEach { it.close() }
            held.clear()
            val failure = answer.fold({ return "opened with no descriptor to spare" }, { it })
            if (failure !is FileFailure.OutOfDescriptors) return "failed as $failure, not OutOfDescriptors"
            if (file.exists()) return "the file it made is still there"
            return null
        } finally {
            held.forEach { it.close() }
        }
    }

    /** Open, read 4 KiB and close three times in a row on the main thread of a new process: open, read and close each in us. */
    fun firstCalls(file: File): String =
        runBlocking {
            val into = BufferFactory.Default.allocate(4096.bytes)
            List(3) {
                var opened = 0L
                var read = 0L
                val start = System.nanoTime()
                into.resetForWrite()
                FileSystem.System
                    .read(path(file)) {
                        opened = System.nanoTime()
                        read(FilePosition.Start, into).fold({ Outcome.Ok }, { error("$it") }).also { read = System.nanoTime() }
                    }.fold({ }, { error("$it") })
                val end = System.nanoTime()
                "${(opened - start) / 1000}/${(read - opened) / 1000}/${(end - read) / 1000}"
            }.joinToString(" ", prefix = "open/read/close(us)=")
        }

    /** 64 KiB reads one in 5 ms on the main thread, from the page cache or from a sparse file's holes (never twice the same one): percentiles in us. */
    fun pacedReads(
        file: File,
        miss: Boolean,
    ): String =
        runBlocking {
            val count = 64 * 1024
            val into = BufferFactory.Default.allocate(count.bytes)
            val times = ArrayList<Long>()
            FileSystem.System
                .read(path(file)) {
                    // One read off the record: the code and the lane's threads are there.
                    read(FilePosition.Start, into).fold({ }, { error("$it") })
                    repeat(if (miss) 400 else 800) { op ->
                        into.resetForWrite()
                        val at = if (miss) (op + 1L) * (2L shl 20) else (op % 16L) * count
                        Thread.sleep(5)
                        val start = System.nanoTime()
                        read(FilePosition.Start + at.bytes, into).fold({ }, { error("$it") })
                        times += (System.nanoTime() - start) / 1000
                    }
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            times.sort()

            fun at(p: Int) = times[(times.size * p / 100).coerceAtMost(times.size - 1)]
            "p50=${at(50)} p90=${at(90)} p99=${at(99)} max=${times.last()}"
        }
}
