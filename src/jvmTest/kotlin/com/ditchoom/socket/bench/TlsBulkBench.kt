package com.ditchoom.socket.bench

import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connectTls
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
 * Args: `host port path transport(loop|nio2) engine(jsse|conscrypt) warmups lines total [downloads-per-line]`, where
 * `total` is the response's length, header included. One line per `downloads-per-line` downloads:
 * `transport engine MiB MiB/s cpu-ms/MiB reads/MiB read-syscalls/MiB` (syscalls from `/proc/self/io`, Linux only).
 */
fun main(args: Array<String>) {
    val host = args[0]
    val port = args[1].toInt()
    val path = args[2]
    val transport = args[3]
    val engine = args[4]
    val warmups = args[5].toInt()
    val rounds = args[6].toInt()
    val total = args[7].toLong()
    val perLine = args.getOrElse(8) { "1" }.toInt()
    System.setProperty("socket.jvm.tcp", transport)
    if (engine == "conscrypt") {
        val provider = Class.forName("org.conscrypt.Conscrypt").getMethod("newProvider").invoke(null) as Provider
        Security.insertProviderAt(provider, 1)
    }
    repeat(warmups) { runBlocking { download(host, port, path, total) } }
    repeat(rounds) {
        val s0 = readSyscalls()
        val c0 = cpuNanos()
        val t0 = System.nanoTime()
        var bytes = 0L
        var reads = 0L
        repeat(perLine) {
            val (b, r) = runBlocking { download(host, port, path, total) }
            bytes += b
            reads += r
        }
        val t1 = System.nanoTime()
        val c1 = cpuNanos()
        val s1 = readSyscalls()
        val mib = bytes.toDouble() / (1 shl 20)
        println(
            listOf(
                transport,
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
): Pair<Long, Long> =
    ClientSocket.connectTls(port, host, TlsConfig.Insecure, TransportConfig.LOW_LATENCY) { socket ->
        val request = "GET /$path HTTP/1.0\r\n\r\n".toReadBuffer()
        while (request.hasRemaining()) socket.write(request, Duration.INFINITE)
        var bytes = 0L
        var reads = 0L
        while (bytes < total) {
            when (val r = socket.read(Duration.INFINITE)) {
                is ReadResult.Data -> {
                    bytes += r.buffer.remaining()
                    reads++
                    r.buffer.freeIfNeeded()
                }
                else -> break
            }
        }
        bytes to reads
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
