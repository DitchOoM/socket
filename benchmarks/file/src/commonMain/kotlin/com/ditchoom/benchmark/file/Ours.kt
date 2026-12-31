package com.ditchoom.benchmark.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.Create
import com.ditchoom.file.Durability
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.Missing
import com.ditchoom.file.System
import com.ditchoom.file.append
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.file.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the coroutine that uses the files runs: it decides what the way to the disk's threads and back costs. */
internal enum class Caller(
    val text: String,
) {
    /** On one thread of its own (`runBlocking`), which sleeps while it waits. */
    OwnThread(""),

    /** On `Dispatchers.Default`, as most coroutines do. */
    Default("-default"),
    ;

    suspend fun calls(run: suspend () -> Unit) =
        when (this) {
            OwnThread -> run()
            Default -> withContext(Dispatchers.Default) { run() }
        }
}

/** This library's `FileSystem.System`, called from a coroutine, one buffer for each file. */
internal class Ours(
    private val machine: Machine,
    private val caller: Caller = Caller.OwnThread,
) : Contender {
    override val name = "ours${caller.text}"

    // One file only: Times takes one thread at a time.
    override fun does(shape: Shape): Boolean = !shape.isSocket && (caller == Caller.OwnThread || shape.files == 1)

    private val fs = FileSystem.System

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = caller.calls { work(shape, dir, times) }

    private suspend fun work(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        if (shape.isLog) return log(shape, path("$dir/log-$name"), times)
        if (shape.files == 1) return one(shape, path("$dir/${fileName(1, 0)}"), times)
        coroutineScope {
            repeat(shape.files) { launch { one(shape, path("$dir/${fileName(shape.files, it)}"), times) } }
        }
    }

    private suspend fun one(
        shape: Shape,
        path: FilePath,
        times: Times,
    ) {
        val buffer = filled(shape.chunk)
        val ops = shape.ops / shape.files
        if (shape.what == What.Write) {
            fs
                .write(path, Create.Existing) {
                    repeat(ops) {
                        buffer.position(0)
                        val start = machine.nowNs()
                        write(FilePosition.Start + shape.placeOf(it).bytes, buffer).orStop()
                        times.add(machine.nowNs() - start)
                    }
                    Outcome.Ok
                }.orStop()
        } else {
            fs
                .read(path) {
                    repeat(ops) {
                        buffer.position(0)
                        buffer.setLimit(shape.chunk)
                        val start = machine.nowNs()
                        val got = read(FilePosition.Start + shape.placeOf(it).bytes, buffer).orStop()
                        times.add(machine.nowNs() - start)
                        check(got.count == shape.chunk) { "read ${got.count} of ${shape.chunk}" }
                    }
                    Outcome.Ok
                }.orStop()
        }
        buffer.freeIfNeeded()
    }

    private suspend fun log(
        shape: Shape,
        path: FilePath,
        times: Times,
    ) {
        fs.delete(path, Missing.Ignore).orStop()
        val records = List(shape.group) { filled(shape.chunk) }
        fs
            .append(path, Create.New) {
                repeat(shape.ops) {
                    for (record in records) record.position(0)
                    val start = machine.nowNs()
                    if (shape.what == What.Gathered) {
                        append(records, shape.durability).orStop()
                    } else {
                        for (record in records) append(record).orStop()
                        if (shape.durability != Durability.InSystem) sync(shape.durability).orStop()
                    }
                    times.add(machine.nowNs() - start)
                }
                Outcome.Ok
            }.orStop()
        for (record in records) record.freeIfNeeded()
    }
}

internal fun path(text: String): FilePath = FilePath.of(text).orStop()

internal fun <T> Outcome<T, Failure>.orStop(): T = fold({ it }, { error("$it") })

/** A buffer of [size] bytes, ready to be written out. */
internal fun filled(size: Int): PlatformBuffer {
    val buffer = BufferFactory.Default.allocate(size.bytes)
    while (buffer.hasRemaining()) buffer.writeByte(7)
    buffer.resetForRead()
    return buffer
}
