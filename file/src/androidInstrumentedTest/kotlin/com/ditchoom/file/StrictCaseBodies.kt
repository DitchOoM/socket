package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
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
}
