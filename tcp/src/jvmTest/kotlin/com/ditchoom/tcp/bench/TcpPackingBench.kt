@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.connect
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.consume
import com.ditchoom.transport.readCopyOrNull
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
 * back what it reads (its own write path packs too) and one client reader counts what returns. `codec` (only when asked for): as
 * `oneway`, each message written as a value through its codec, which packs them into the link's runs under its send budget.
 * Write syscalls come from `/proc/self/io` (`syscw`: write and writev; the server only reads in `oneway`) and data
 * segments from `ss` on the client's socket, so both are Linux only and print `-` elsewhere.
 *
 * Args: `host` (`::1` on WSL2, where 127.0.0.1 is a virtual NIC), seconds per cell, rounds, then optional filters
 * `modes=oneway,echo,codec sizes=16,128 writers=1,8,64 nodelay=on,off`.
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

/** A message of [size] bytes, copied whole. */
private class Copied(
    size: Int,
) : Codec<ReadBuffer> {
    override val wireSize: WireSize = WireSize.exact(size.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer = error("only written")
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
    val options = if (noDelay) TcpOptions.Default.withNoDelay() else TcpOptions.Default
    val config = TransportConfig.Default
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = PlatformTcpListener.allocate(TcpConfig.server(config, options = options))
    val accepted = server.bind(BindTo.at(IpAddress(host), LocalPort.Ephemeral))
    val received = AtomicLong()
    val echo = mode == "echo"
    serverScope.launch {
        accepted.collect { peer ->
            launch {
                try {
                    while (true) {
                        if (echo) {
                            val b = peer.readCopyOrNull() ?: break
                            while (b.hasRemaining()) peer.writeAvailable(b, Duration.INFINITE)
                            b.freeIfNeeded()
                        } else {
                            received.addAndGet(peer.read { consume() }.fold({ it }, { break }).toLong())
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    peer.close()
                }
            }
        }
    }
    val client = TcpConnection.connect(Dial(host, server.port()), config, options = options).orReturn { error("no connection: $it") }
    val localPort = client.localPort()
    val running = AtomicBoolean(true)
    val echoed = AtomicLong()
    val result =
        coroutineScope {
            val load = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            repeat(writers) {
                load.launch {
                    val msg = BufferFactory.Default.allocate(size.bytes)
                    repeat(size) { msg.writeByte(7) }
                    val codec = Copied(size)
                    try {
                        while (running.get()) {
                            msg.position(0)
                            msg.setLimit(size)
                            if (mode == "codec") {
                                client.write(msg, codec).orReturn { error("not written: $it") }
                            } else {
                                while (msg.hasRemaining()) client.writeAvailable(msg, Duration.INFINITE)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            if (echo) {
                load.launch {
                    try {
                        while (true) {
                            echoed.addAndGet(client.read { consume() }.fold({ it }, { break }).toLong())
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
