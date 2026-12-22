@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.benchmark.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.Durability
import com.ditchoom.file.FilePath
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.LockAnswer
import com.ditchoom.file.Missing
import com.ditchoom.file.System
import com.ditchoom.file.append
import com.ditchoom.file.read
import com.ditchoom.file.reader
import com.ditchoom.file.replace
import com.ditchoom.file.write
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import java.io.File

/**
 * What an app does with files, so that the profile :file ships names the code of it: a store's log that is appended to and synced, a
 * record replaced whole, reads at a place and in sequence, and the calls around them.
 */
internal suspend fun fileWorkload(
    folder: File,
    rounds: Int,
) {
    val fs = FileSystem.System
    val dir = path(File(folder, "file-workload"))
    val log = path(File(folder, "file-workload/log"))
    val record = path(File(folder, "file-workload/record"))
    val bytes = BufferFactory.Default.allocate(RECORD_BYTES.bytes)
    repeat(RECORD_BYTES) { bytes.writeByte(7) }
    bytes.resetForRead()
    val into = BufferFactory.Default.allocate(RECORD_BYTES.bytes)
    try {
        fs.createDirectories(dir).orReturn { error("$it") }
        when (val answer = fs.lock(dir).orReturn { error("$it") }) {
            is LockAnswer.Held -> answer.lock.release()
            else -> Unit
        }
        repeat(rounds) { round ->
            fs
                .append(log) {
                    repeat(4) {
                        bytes.position(0)
                        append(bytes, if (it == 0) Durability.Ordered else Durability.None).orReturn { why -> error("$why") }
                    }
                    bytes.position(0)
                    append(listOf(bytes), Durability.Flushed).orReturn { why -> error("$why") }
                    Outcome.Ok
                }.orReturn { error("$it") }
            fs
                .replace(record, Durability.Ordered) {
                    bytes.position(0)
                    write(FilePosition.Start, bytes)
                }.orReturn { error("$it") }
            fs
                .write(record) {
                    bytes.position(0)
                    write(FilePosition.Start, bytes)
                    sync(Durability.Ordered)
                }.orReturn { error("$it") }
            fs
                .read(log) {
                    into.resetForWrite()
                    read(FilePosition.Start, into).orReturn { why -> error("$why") }
                    read(FilePosition.Start, RECORD_BYTES.bytes) { skip() }.orReturn { why -> error("$why") }
                    reader().readEach { skip() }
                    size()
                }.orReturn { error("round $round: $it") }
            fs.metadata(log).orReturn { error("$it") }
        }
        fs.listEach(dir) { _, _ -> }.orReturn { error("$it") }
        fs.delete(record, Missing.Ignore).orReturn { error("$it") }
        fs.delete(log).orReturn { error("$it") }
    } finally {
        bytes.freeIfNeeded()
        into.freeIfNeeded()
    }
}

private fun path(file: File): FilePath = FilePath.of(file.path).orReturn { error("$it") }

private const val RECORD_BYTES = 4096
