@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.writeOrThrow
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.consume
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.management.ManagementFactory
import java.security.Provider
import java.security.Security
import kotlin.time.Duration

/**
 * A bulk download over TLS: CPU per MiB and throughput of the client's read path.
 *
 * Not a test: a `main` run by hand on the jvmTest classpath. The server is outside this process (so the CPU counted is
 * the client's alone): `openssl s_server -WWW -accept <port> -cert c.pem -key k.pem` in a directory holding the file.
 * Args: `host port path engine(jsse|conscrypt|plain) warmups lines total [downloads-per-line [read-chunk]]`, where
 * `total` is the response's length, header included. One line per `downloads-per-line` downloads:
 * `engine MiB MiB/s cpu-ms/MiB reads/MiB read-syscalls/MiB` (syscalls from `/proc/self/io`, Linux only).
 */
fun main(args: Array<String>) {
    val host = args[0]
    val port = args[1].toInt()
    val path = args[2]
    val engine = args[3]
    val warmups = args[4].toInt()
    val rounds = args[5].toInt()
    val total = args[6].toLong()
    val perLine = args.getOrElse(7) { "1" }.toInt()
    // The transport's read chunk (IoTuning.readBufferSize); the default when absent.
    val chunk = args.getOrNull(8)?.toInt()
    if (engine == "conscrypt") {
        val provider = Class.forName("org.conscrypt.Conscrypt").getMethod("newProvider").invoke(null) as Provider
        Security.insertProviderAt(provider, 1)
    }
    repeat(warmups) { runBlocking { download(host, port, path, total, engine, chunk) } }
    repeat(rounds) {
        val s0 = readSyscalls()
        val c0 = cpuNanos()
        val t0 = System.nanoTime()
        var bytes = 0L
        var reads = 0L
        repeat(perLine) {
            val (b, r) = runBlocking { download(host, port, path, total, engine, chunk) }
            bytes += b
            reads += r
        }
        val t1 = System.nanoTime()
        val c1 = cpuNanos()
        val s1 = readSyscalls()
        val mib = bytes.toDouble() / (1 shl 20)
        println(
            listOf(
                engine,
                "%.1f".format(mib),
                "%.1f".format(mib / ((t1 - t0) / 1e9)),
                "%.2f".format((c1 - c0) / 1e6 / mib),
                "%.1f".format(reads / mib),
                if (s0 < 0) "-" else "%.1f".format((s1 - s0) / mib),
            ).joinToString("\t"),
        )
        System.out.flush()
    }
}

/** Bytes and reads of one whole download, response header included. */
private suspend fun download(
    host: String,
    port: Int,
    path: String,
    total: Long,
    engine: String,
    chunk: Int?,
): Pair<Long, Long> {
    val io = chunk?.let { IoTuning.Default.withReadBufferSize(it.bytes) } ?: IoTuning.Default
    val config = TransportConfig.Default.withIo(io)
    val options = TcpOptions.Default
    return if (engine == "plain") {
        val socket =
            TcpConnection.connect(Dial(host, port), ClientTls.Plaintext, options = options, config = config).orReturn {
                error("no connection: $it")
            }
        try {
            fetch(socket, path, total)
        } finally {
            socket.close()
        }
    } else {
        connectTcp(Dial(host, port), TlsConfig.Insecure, options = options, config = config) {
            val socket = this
            fetch(socket, path, total)
        }.orReturn { error("no connection: $it") }
    }
}

private suspend fun fetch(
    socket: TcpConnection,
    path: String,
    total: Long,
): Pair<Long, Long> {
    val request = "GET /$path HTTP/1.0\r\n\r\n".toReadBuffer()
    while (request.hasRemaining()) socket.writeOrThrow(request, Duration.INFINITE)
    var bytes = 0L
    var reads = 0L
    while (bytes < total) {
        bytes += socket.read { consume() }.fold({ it }, { break })
        reads++
    }
    return bytes to reads
}

private val procIo = File("/proc/self/io")

private fun readSyscalls(): Long =
    if (procIo.exists()) {
        procIo
            .readLines()
            .first { it.startsWith("syscr:") }
            .substringAfter(':')
            .trim()
            .toLong()
    } else {
        -1
    }

private fun cpuNanos(): Long = (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime
