package com.ditchoom.socket.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connect
import com.ditchoom.socket.connectTls
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * Measurement-only TCP harness for one question: owned loop vs NIO2 on a host where the loop never ran (Windows).
 * Never merged. The client (this library's socket, `-Dsocket.jvm.tcp=loop|nio2`) and the peer are separate JVMs, so the
 * client process CPU is the client alone.
 *
 * Peer: `peer <tls 0|1> <keystore.p12>` prints `PORT n`. Client: `<rtt|bulk|setup> <tls 0|1> <port> [size]`.
 * Wire: first byte `E` echoes everything after it; `B` + 8-byte length drains that many bytes and acks one byte.
 */
object WinTcpBench {
    private const val PASS = "changeit"

    @JvmStatic
    fun main(args: Array<String>) {
        run(args)
        if (args[0] != "peer") {
            val loops = Thread.getAllStackTraces().keys.count { it.name.startsWith("socket-loop") }
            println("TRANSPORT socket-loop-threads=$loops property=${System.getProperty("socket.jvm.tcp")}")
        }
    }

    private fun run(args: Array<String>) {
        when (args[0]) {
            "peer" -> peer(args[1] == "1", args[2])
            "rtt" -> client(args[2].toInt(), args[1] == "1") { rtt(it, args[3].toInt()) }
            "bulk" -> client(args[2].toInt(), args[1] == "1") { bulk(it, args[3].toLong()) }
            "setup" -> setup(args[2].toInt(), args[1] == "1", args[3].toInt())
            else -> error("unknown mode ${args[0]}")
        }
    }

    private fun peer(
        tls: Boolean,
        keystore: String,
    ) {
        val server =
            if (tls) {
                val ks = KeyStore.getInstance("PKCS12").apply { File(keystore).inputStream().use { load(it, PASS.toCharArray()) } }
                val kmf = KeyManagerFactory.getInstance("SunX509").apply { init(ks, PASS.toCharArray()) }
                val ctx = SSLContext.getInstance("TLSv1.3").apply { init(kmf.keyManagers, null, null) }
                ctx.serverSocketFactory.createServerSocket(0, 512, InetAddress.getByName("127.0.0.1"))
            } else {
                ServerSocket(0, 512, InetAddress.getByName("127.0.0.1"))
            }
        println("PORT ${server.localPort}")
        System.out.flush()
        while (true) {
            val s = server.accept()
            thread(isDaemon = true) {
                try {
                    s.tcpNoDelay = true
                    val input = s.getInputStream()
                    val out = s.getOutputStream()
                    val buf = ByteArray(64 * 1024)
                    val tag = input.read()
                    if (tag == 'E'.code) {
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            out.flush()
                        }
                    } else if (tag == 'B'.code) {
                        var left = DataInputStream(input).readLong()
                        while (left > 0) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n < 0) break
                            left -= n
                        }
                        out.write(1)
                        out.flush()
                    } else {
                        out.write(1)
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { s.close() }
                }
            }
        }
    }

    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    private fun cpuNs() = os.processCpuTime

    private fun client(
        port: Int,
        tls: Boolean,
        body: suspend (ClientSocket) -> Unit,
    ) = runBlocking {
        if (tls) {
            ClientSocket.connectTls(port, "127.0.0.1", TlsConfig.Insecure, TransportConfig.LOW_LATENCY) { body(it) }
        } else {
            val c = ClientSocket.connect(port, "127.0.0.1")
            try {
                body(c)
            } finally {
                c.close()
            }
        }
    }

    private suspend fun writeAll(
        s: ClientSocket,
        b: PlatformBuffer,
    ) = s.writeFully(b, Duration.INFINITE)

    private suspend fun readN(
        s: ClientSocket,
        n: Int,
    ) {
        var got = 0
        while (got < n) {
            when (val r = s.read(Duration.INFINITE)) {
                is ReadResult.Data -> {
                    got += r.buffer.remaining()
                    r.buffer.freeIfNeeded()
                }
                else -> error("peer ended")
            }
        }
    }

    private suspend fun rtt(
        s: ClientSocket,
        size: Int,
    ) {
        val first = BufferFactory.Default.allocate(1)
        first.writeByte('E'.code.toByte())
        first.resetForRead()
        writeAll(s, first)
        val m = BufferFactory.Default.allocate(size)
        repeat(size) { m.writeByte(7) }

        suspend fun trip() {
            m.position(0)
            m.setLimit(size)
            writeAll(s, m)
            readN(s, size)
        }
        repeat(30_000) { trip() }
        val trips = 60_000
        val samples = LongArray(trips)
        val c0 = cpuNs()
        for (i in 0 until trips) {
            val t0 = System.nanoTime()
            trip()
            samples[i] = System.nanoTime() - t0
        }
        val cpu = cpuNs() - c0
        samples.sort()
        println(
            "RTT size=$size p50_us=%.1f p99_us=%.1f cpu_us_per_trip=%.2f".format(
                samples[trips / 2] / 1e3,
                samples[trips * 99 / 100] / 1e3,
                cpu / 1e3 / trips,
            ),
        )
    }

    private suspend fun bulk(
        s: ClientSocket,
        mib: Long,
    ) {
        val total = mib * 1024 * 1024
        val hdr = BufferFactory.Default.allocate(9)
        hdr.writeByte('B'.code.toByte())
        hdr.writeLong(total)
        hdr.resetForRead()
        writeAll(s, hdr)
        val chunk = BufferFactory.Default.allocate(64 * 1024)
        repeat(64 * 1024) { chunk.writeByte(3) }
        val c0 = cpuNs()
        val t0 = System.nanoTime()
        var sent = 0L
        while (sent < total) {
            chunk.position(0)
            chunk.setLimit(64 * 1024)
            writeAll(s, chunk)
            sent += 64 * 1024
        }
        readN(s, 1)
        val ns = System.nanoTime() - t0
        val cpu = cpuNs() - c0
        println("BULK mib=$mib mib_per_s=%.1f cpu_ms_per_mib=%.3f".format(mib / (ns / 1e9), cpu / 1e6 / mib))
    }

    private fun setup(
        port: Int,
        tls: Boolean,
        n: Int,
    ) = runBlocking {
        suspend fun once() {
            val one = BufferFactory.Default.allocate(1)
            one.writeByte('S'.code.toByte())
            one.resetForRead()
            if (tls) {
                ClientSocket.connectTls(port, "127.0.0.1", TlsConfig.Insecure, TransportConfig.LOW_LATENCY) {
                    writeAll(it, one)
                    readN(it, 1)
                }
            } else {
                val c = ClientSocket.connect(port, "127.0.0.1")
                try {
                    writeAll(c, one)
                    readN(c, 1)
                } finally {
                    c.close()
                }
            }
        }
        repeat(50) { once() }
        val c0 = cpuNs()
        val t0 = System.nanoTime()
        repeat(n) { once() }
        val ns = System.nanoTime() - t0
        val cpu = cpuNs() - c0
        println("SETUP n=$n us_per_connect=%.1f cpu_us_per_connect=%.1f".format(ns / 1e3 / n, cpu / 1e3 / n))
    }
}
