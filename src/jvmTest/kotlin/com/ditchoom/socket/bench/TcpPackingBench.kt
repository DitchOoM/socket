package com.ditchoom.socket.bench

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.allocate
import com.ditchoom.socket.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Many small writes on one TCP connection while earlier ones are in flight: does the write path coalesce them?
 *
 * Not a test: a `main` run by hand on the jvmTest classpath (`java -cp <jvmTest runtime classpath> …TcpPackingBenchKt`).
 * One line per cell on stdout, tab-separated:
 * `mode size writers nodelay msgs/s write-syscalls/msg data-segments/msg cpu-ms/MiB`.
 * `oneway`: every writer writes [size]-byte messages back to back; the server only reads. `echo`: the server writes
 * back what it reads (its own write path packs too) and one client reader counts what returns.
 * Write syscalls come from `/proc/self/io` (`syscw`: write and writev; the server only reads in `oneway`) and data
 * segments from `ss` on the client's socket, so both are Linux only and print `-` elsewhere.
 *
 * Args: `host` (`::1` on WSL2, where 127.0.0.1 is a virtual NIC), seconds per cell, rounds, then optional filters
 * `modes=oneway,echo sizes=16,128 writers=1,8,64 nodelay=on,off`.
 */
fun main(args: Array<String>) {
    val host = args.getOrElse(0) { "127.0.0.1" }
    val seconds = args.getOrElse(1) { "3" }.toInt()
    val rounds = args.getOrElse(2) { "1" }.toInt()
    val opts = args.drop(3).associate { it.substringBefore('=') to it.substringAfter('=').split(',') }
    val modes = opts["modes"] ?: listOf("oneway", "echo")
    val sizes = (opts["sizes"] ?: listOf("16", "128")).map(String::toInt)
    val writerCounts = (opts["writers"] ?: listOf("1", "8", "64")).map(String::toInt)
    val noDelays = opts["nodelay"] ?: listOf("on", "off")
    repeat(rounds) { round ->
        for (mode in modes) {
            for (size in sizes) {
                for (writers in writerCounts) {
                    for (nd in noDelays) {
                        val r = runBlocking { cell(host, mode, size, writers, nd == "on", seconds) }
                        println("$round\t$mode\t$size\t$writers\t$nd\t${r.joinToString("\t")}")
                        System.out.flush()
                    }
                }
            }
        }
    }
}

private val procIo = File("/proc/self/io")

private fun writeSyscalls(): Long =
    if (procIo.exists()) {
        procIo
            .readLines()
            .first { it.startsWith("syscw:") }
            .substringAfter(':')
            .trim()
            .toLong()
    } else {
        -1
    }

/** `data_segs_out` of the established socket whose local port is [port], or -1. */
private fun dataSegmentsOut(port: Int): Long {
    if (!procIo.exists()) return -1
    val out =
        ProcessBuilder("ss", "-tinH", "state", "established", "( sport = :$port )")
            .redirectErrorStream(true)
            .start()
            .inputStream
            .bufferedReader()
            .readText()
    return Regex("data_segs_out:(\\d+)")
        .find(out)
        ?.groupValues
        ?.get(1)
        ?.toLong() ?: -1
}

private fun cpuNanos(): Long = (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime

private suspend fun cell(
    host: String,
    mode: String,
    size: Int,
    writers: Int,
    noDelay: Boolean,
    seconds: Int,
): List<String> {
    val config = if (noDelay) TransportConfig.Default.withNoDelay() else TransportConfig.Default
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = ServerSocket.allocate(config)
    val accepted = server.bind(0, host)
    val received = AtomicLong()
    val echo = mode == "echo"
    serverScope.launch {
        accepted.collect { peer ->
            launch {
                try {
                    while (true) {
                        when (val r = peer.read(Duration.INFINITE)) {
                            is ReadResult.Data -> {
                                val b = r.buffer
                                if (echo) {
                                    while (b.hasRemaining()) peer.write(b, Duration.INFINITE)
                                } else {
                                    received.addAndGet(b.remaining().toLong())
                                }
                                b.freeIfNeeded()
                            }
                            else -> break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    peer.close()
                }
            }
        }
    }
    val client = ClientSocket.connect(host, server.port(), config).orReturn { error("no connection: $it") }
    val localPort = client.localPort()
    val running = AtomicBoolean(true)
    val echoed = AtomicLong()
    val result =
        coroutineScope {
            val load = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            repeat(writers) {
                load.launch {
                    val msg = BufferFactory.Default.allocate(size)
                    repeat(size) { msg.writeByte(7) }
                    try {
                        while (running.get()) {
                            msg.position(0)
                            msg.setLimit(size)
                            while (msg.hasRemaining()) client.write(msg, Duration.INFINITE)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            if (echo) {
                load.launch {
                    try {
                        while (true) {
                            when (val r = client.read(Duration.INFINITE)) {
                                is ReadResult.Data -> {
                                    echoed.addAndGet(r.buffer.remaining().toLong())
                                    r.buffer.freeIfNeeded()
                                }
                                else -> break
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            val counter = if (echo) echoed else received
            delay(1000) // warm-up
            val b0 = counter.get()
            val s0 = writeSyscalls()
            val d0 = dataSegmentsOut(localPort)
            val c0 = cpuNanos()
            val t0 = System.nanoTime()
            delay(seconds * 1000L)
            val b1 = counter.get()
            val s1 = writeSyscalls()
            val d1 = dataSegmentsOut(localPort)
            val c1 = cpuNanos()
            val t1 = System.nanoTime()
            running.set(false)
            client.close()
            delay(50.milliseconds)
            load.cancel()
            val msgs = (b1 - b0).toDouble() / size
            val perSec = msgs / ((t1 - t0) / 1e9)
            val mib = (b1 - b0).toDouble() / (1 shl 20)
            listOf(
                "%.0f".format(perSec),
                if (s0 < 0) "-" else "%.3f".format((s1 - s0) / msgs),
                if (d0 < 0 || d1 < 0) "-" else "%.3f".format((d1 - d0) / msgs),
                "%.1f".format((c1 - c0) / 1e6 / mib),
            )
        }
    server.close()
    serverScope.cancel()
    return result
}
