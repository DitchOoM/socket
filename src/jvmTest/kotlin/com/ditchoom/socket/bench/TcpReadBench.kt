package com.ditchoom.socket.bench

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.allocate
import com.ditchoom.socket.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.time.Duration

/**
 * The read path's cost per read: a bulk download and a 64-byte round trip over loopback, over the owned loops.
 * Not a test: a `main` run by hand on the jvmTest classpath.
 *
 * One tab-separated line per cell on stdout:
 * - `bulk`: `bulk transport MiB MiB/s cpu-ms/MiB reads/MiB B/read` (B/read: every thread's allocation over the reads)
 * - `rtt`: `rtt transport trips p50-us p99-us cpu-us/trip B/trip`
 *
 * `-Dbench.observe=true` puts an observer on the client's connection.
 *
 * Args: `host` (`::1` on WSL2), `mode` (`bulk` or `rtt`), MiB per bulk or trips per rtt, warm-up repeats, measured repeats.
 */
fun main(args: Array<String>) {
    val host = args.getOrElse(0) { "127.0.0.1" }
    val mode = args.getOrElse(1) { "bulk" }
    val amount = args.getOrElse(2) { if (mode == "bulk") "256" else "20000" }.toInt()
    val warm = args.getOrElse(3) { "3" }.toInt()
    val reps = args.getOrElse(4) { "5" }.toInt()
    val transport = "loop"
    runBlocking {
        when (mode) {
            "bulk" -> {
                repeat(warm) { bulk(host, amount) }
                repeat(reps) { println("bulk\t$transport\t${bulk(host, amount).joinToString("\t")}") }
            }
            else -> {
                repeat(warm) { rtt(host, amount) }
                repeat(reps) { println("rtt\t$transport\t${rtt(host, amount).joinToString("\t")}") }
            }
        }
    }
}

/** With -Dbench.observe=true the client is told to an observer that keeps nothing: what observing costs. */
@OptIn(ExperimentalSansIoApi::class)
private fun observed(config: TransportConfig): TransportConfig =
    if (System.getProperty("bench.observe") == "true") config.withObserver(Observer { }) else config

private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

private fun cpuNanos(): Long = (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime

/** Every live thread's allocated bytes, summed: a read's cost lands on the caller, the loop, or a dispatcher. */
private fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(threads.allThreadIds).sum()

private suspend fun bulk(
    host: String,
    mib: Int,
): List<String> {
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val server = ServerSocket.allocate(TransportConfig.Default)
    val accepted = server.bind(0, host)
    val chunk = BufferFactory.Default.allocate(1 shl 20)
    repeat(1 shl 20) { chunk.writeByte(7) }
    serverScope.launch {
        val peer = accepted.first()
        try {
            repeat(mib) {
                chunk.position(0)
                chunk.setLimit(1 shl 20)
                while (chunk.hasRemaining()) peer.write(chunk, Duration.INFINITE)
            }
        } finally {
            peer.close()
        }
    }
    val client = ClientSocket.connect(host, server.port(), observed(TransportConfig.Default)).orReturn { error("no connection: $it") }
    val total = mib.toLong() shl 20
    var got = 0L
    var reads = 0L
    val c0 = cpuNanos()
    val a0 = allocatedBytes()
    val t0 = System.nanoTime()
    while (got < total) {
        when (val r = client.read(Duration.INFINITE)) {
            is ReadResult.Data -> {
                got += r.buffer.remaining()
                reads++
                r.buffer.freeIfNeeded()
            }
            else -> break
        }
    }
    val t1 = System.nanoTime()
    val a1 = allocatedBytes()
    val c1 = cpuNanos()
    client.close()
    server.close()
    serverScope.cancel()
    val gotMib = got.toDouble() / (1 shl 20)
    return listOf(
        "%.0f".format(gotMib),
        "%.0f".format(gotMib / ((t1 - t0) / 1e9)),
        "%.2f".format((c1 - c0) / 1e6 / gotMib),
        "%.1f".format(reads / gotMib),
        "%.1f".format((a1 - a0).toDouble() / reads),
    )
}

private suspend fun rtt(
    host: String,
    trips: Int,
): List<String> {
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val config = TransportConfig.Default.withNoDelay()
    val server = ServerSocket.allocate(config)
    val accepted = server.bind(0, host)
    serverScope.launch {
        val peer = accepted.first()
        try {
            while (true) {
                when (val r = peer.read(Duration.INFINITE)) {
                    is ReadResult.Data -> {
                        val b = r.buffer
                        while (b.hasRemaining()) peer.write(b, Duration.INFINITE)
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
    val client = ClientSocket.connect(host, server.port(), observed(config)).orReturn { error("no connection: $it") }
    val request = BufferFactory.Default.allocate(SIZE)
    repeat(SIZE) { request.writeByte('r'.code.toByte()) }
    val lat = LongArray(trips)
    val c0 = cpuNanos()
    val a0 = allocatedBytes()
    for (i in 0 until trips) {
        val s = System.nanoTime()
        request.position(0)
        request.setLimit(SIZE)
        while (request.hasRemaining()) client.write(request, Duration.INFINITE)
        var got = 0
        while (got < SIZE) {
            when (val r = client.read(Duration.INFINITE)) {
                is ReadResult.Data -> {
                    got += r.buffer.remaining()
                    r.buffer.freeIfNeeded()
                }
                else -> error("peer ended")
            }
        }
        lat[i] = System.nanoTime() - s
    }
    val a1 = allocatedBytes()
    val c1 = cpuNanos()
    client.close()
    server.close()
    serverScope.cancel()
    lat.sort()
    return listOf(
        trips.toString(),
        "%.1f".format(lat[trips / 2] / 1e3),
        "%.1f".format(lat[trips * 99 / 100] / 1e3),
        "%.2f".format((c1 - c0) / 1e3 / trips),
        "%.1f".format((a1 - a0).toDouble() / trips),
    )
}

private const val SIZE = 64
