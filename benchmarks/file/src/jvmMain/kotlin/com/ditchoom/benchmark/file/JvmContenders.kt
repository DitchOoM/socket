package com.ditchoom.benchmark.file

import com.ditchoom.file.Durability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileHandle
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** The process that runs the JVM's contenders. */
object JvmContenders {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            serve(
                JvmMachine,
                listOf(Ours(JvmMachine), Ours(JvmMachine, Caller.Default), Nio(NioCaller.Blocked), Nio(NioCaller.Suspended), Okio),
                args[0],
            )
        }
}

internal object JvmMachine : Machine {
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    override fun nowNs(): Long = System.nanoTime()

    override fun cpuNs(): Long = os.processCpuTime

    override val unit = "bytes"

    override suspend fun allocated(run: suspend () -> Unit): Long {
        val before = threads.totalThreadAllocatedBytes
        run()
        return threads.totalThreadAllocatedBytes - before
    }

    override suspend fun nextLine(): String = readln()
}

private enum class NioCaller(
    val text: String,
) {
    /** On the caller's thread: the JVM's ceiling. */
    Blocked("nio"),

    /** `withContext(Dispatchers.IO)` around each call: what a program with coroutines does. */
    Suspended("nio-io"),
}

/** `FileChannel` with one direct buffer for each file. */
private class Nio(
    private val caller: NioCaller,
) : Contender {
    override val name = caller.text

    private suspend inline fun call(crossinline block: () -> Unit) =
        when (caller) {
            NioCaller.Blocked -> block()
            NioCaller.Suspended -> withContext(Dispatchers.IO) { block() }
        }

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        if (shape.isLog) return log(shape, File("$dir/log-$name"), times)
        coroutineScope { repeat(shape.files) { launch { one(shape, File("$dir/${fileName(shape.files, it)}"), times) } } }
    }

    private suspend fun one(
        shape: Shape,
        file: File,
        times: Times,
    ) {
        val buffer = ByteBuffer.allocateDirect(shape.chunk)
        FileChannel.open(file.toPath(), READ, WRITE).use { channel ->
            repeat(shape.ops / shape.files) {
                buffer.clear()
                val at = shape.placeOf(it)
                val start = System.nanoTime()
                call { if (shape.what == What.Write) channel.write(buffer, at) else channel.read(buffer, at) }
                times.add(System.nanoTime() - start)
                check(!buffer.hasRemaining())
            }
        }
    }

    private suspend fun log(
        shape: Shape,
        file: File,
        times: Times,
    ) {
        Files.deleteIfExists(file.toPath())
        val records = Array(shape.group) { ByteBuffer.allocateDirect(shape.chunk) }
        FileChannel.open(file.toPath(), APPEND, CREATE_NEW).use { channel ->
            repeat(shape.ops) {
                for (record in records) record.clear()
                val start = System.nanoTime()
                if (shape.what == What.Gathered) {
                    call { while (records.last().hasRemaining()) channel.write(records) }
                } else {
                    for (record in records) call { channel.write(record) }
                }
                if (shape.durability != Durability.InSystem) call { channel.force(shape.durability == Durability.OnDisk) }
                times.add(System.nanoTime() - start)
            }
        }
    }
}

/** Okio's `FileHandle` on the caller's thread, and its buffered appending sink for the logs. */
private object Okio : Contender {
    override val name = "okio"
    private val system = FileSystem.SYSTEM

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        if (shape.isLog) return log(shape, "$dir/log-$name", times)
        val handles =
            List(shape.files) {
                val path = "$dir/${fileName(shape.files, it)}".toPath()
                if (shape.what == What.Write) system.openReadWrite(path) else system.openReadOnly(path)
            }
        val content = ByteArray(shape.chunk) { 7 }
        repeat(shape.ops) { one(shape, handles[it % shape.files], shape.placeOf(it / shape.files), content, times) }
        for (handle in handles) handle.close()
    }

    private fun one(
        shape: Shape,
        handle: FileHandle,
        at: Long,
        content: ByteArray,
        times: Times,
    ) {
        val buffer = Buffer()
        if (shape.what == What.Write) buffer.write(content)
        val start = System.nanoTime()
        if (shape.what == What.Write) {
            handle.write(at, buffer, shape.chunk.toLong())
        } else {
            var left = shape.chunk.toLong()
            while (left > 0) left -= handle.read(at + shape.chunk - left, buffer, left)
        }
        times.add(System.nanoTime() - start)
        buffer.clear()
    }

    private fun log(
        shape: Shape,
        path: String,
        times: Times,
    ) {
        system.delete(path.toPath())
        val record = ByteArray(shape.chunk) { 7 }
        system.openReadWrite(path.toPath()).use { handle ->
            handle.appendingSink().buffer().use { sink ->
                repeat(shape.ops) {
                    val start = System.nanoTime()
                    repeat(shape.group) {
                        sink.write(record)
                        if (shape.what == What.Each) sink.emit()
                    }
                    sink.emit()
                    // Okio has one level of sync.
                    if (shape.durability != Durability.InSystem) handle.flush()
                    times.add(System.nanoTime() - start)
                }
            }
        }
    }
}
