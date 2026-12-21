@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp.bench

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsClientContexts
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connectTcp
import com.ditchoom.tcp.echoUntilEnd
import com.ditchoom.tcp.testServerIdentity
import com.ditchoom.tcp.testServerTlsContext
import com.ditchoom.tcp.writeAll
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * The TLS server's cost, one cell of the 2x2 per run: `server(ours|jsse) client(ours|jsse) rounds`. Not a test: a `main`
 * run by hand on the jvmTest classpath. Prints, per round, `RESULT key=value ...` lines:
 *  - echo64 / echo16k: round trips on one connection (p50, p99, whole-process allocation per trip);
 *  - hsFull: connect + full handshake + 1 B echo + close, sessions dropped before each (p50, per second, allocation);
 *  - hsResumed: the same with the client's session cache kept (a TLS 1.3 ticket).
 */
fun main(args: Array<String>) {
    val serverKind = args[0]
    val clientKind = args[1]
    val rounds = args.getOrElse(2) { "1" }.toInt()
    val only = args.getOrElse(3) { "" }
    val bench = TlsServerBench(serverKind == "ours", clientKind == "ours", only)
    bench.run(rounds)
    System.exit(0)
}

private class TlsServerBench(
    private val oursServer: Boolean,
    private val oursClient: Boolean,
    private val only: String,
) {
    private fun wants(metric: String) = only.isEmpty() || only.split(',').contains(metric)

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocated(): Long = threads.getThreadAllocatedBytes(threads.allThreadIds).filter { it >= 0 }.sum() + retired.get()

    private fun cpu(): Long = threads.allThreadIds.sumOf { threads.getThreadCpuTime(it).coerceAtLeast(0) } + retiredCpu.get()

    private val retiredCpu =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Allocation of the JSSE echo threads that ended, so a thread per connection is counted. */
    private val retired =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Bytes allocated by live threads, by name with its digits dropped. */
    private fun byThread(): Map<String, Long> {
        val ids = threads.allThreadIds
        val out = HashMap<String, Long>()
        for (info in threads.getThreadInfo(ids)) {
            info ?: continue
            val bytes = threads.getThreadAllocatedBytes(info.threadId)
            if (bytes > 0) out.merge(info.threadName.replace(Regex("\\d+"), "N"), bytes, Long::plus)
        }
        if (retired.get() > 0) out.merge("jsse-echo(ended)", retired.get(), Long::plus)
        return out
    }

    private val trustAll: SSLContext =
        SSLContext.getInstance("TLS").apply {
            init(
                null,
                arrayOf<TrustManager>(
                    object : X509TrustManager {
                        override fun checkClientTrusted(
                            chain: Array<out X509Certificate>?,
                            authType: String?,
                        ) = Unit

                        override fun checkServerTrusted(
                            chain: Array<out X509Certificate>?,
                            authType: String?,
                        ) = Unit

                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    },
                ),
                null,
            )
        }

    private val clientConfig =
        TcpConfig.client(
            TransportConfig.Default,
            tls = TlsConfig.Insecure,
            options = TcpOptions.Default.withNoDelay(),
        )

    private fun dropSessions() {
        val context = if (oursClient) TlsClientContexts.Process.of(TlsConfig.Insecure) else trustAll
        val sessions = context.clientSessionContext
        for (id in sessions.ids.toList()) sessions.getSession(id)?.invalidate()
    }

    private fun report(
        key: String,
        samples: LongArray,
        allocPerOp: Long,
        total: Long,
        cpuNs: Long,
    ) {
        samples.sort()
        val n = samples.size
        println(
            "RESULT $key p50=%.1f p99=%.1f perSec=%.0f allocB=%d cpuUs=%.1f".format(
                samples[n / 2] / 1e3,
                samples[n * 99 / 100] / 1e3,
                n / (total / 1e9),
                allocPerOp,
                cpuNs / 1e3 / n,
            ),
        )
        System.out.flush()
    }

    fun run(rounds: Int) =
        runBlocking {
            var stop: suspend () -> Unit
            val port: Int
            if (oursServer) {
                val bound =
                    TcpListener
                        .bind(
                            BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            TcpConfig.server(
                                TransportConfig.Default,
                                tls = TlsServerConfig.of(testServerIdentity()),
                                options = TcpOptions.Default.withNoDelay(),
                            ),
                            (Backlog.AtMost.of(1024) as Backlog.AtMost.Made.Ok).backlog,
                        ).orReturn { error("not bound: $it") }
                val serving = launch(Dispatchers.Default) { bound.serve { echoUntilEnd() } }
                port = bound.port.number
                stop = {
                    serving.cancel()
                    bound.stopAccepting()
                }
            } else {
                val server =
                    testServerTlsContext().serverSocketFactory.createServerSocket(
                        0,
                        1024,
                        InetAddress.getByName("127.0.0.1"),
                    ) as SSLServerSocket
                thread(isDaemon = true, name = "bench-jsse-accept") {
                    while (true) {
                        val peer =
                            try {
                                server.accept()
                            } catch (_: Exception) {
                                break
                            }
                        thread(isDaemon = true, name = "bench-jsse-echo") {
                            try {
                                peer.tcpNoDelay = true
                                val input = peer.getInputStream()
                                val output = peer.getOutputStream()
                                val chunk = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(chunk)
                                    if (n < 0) break
                                    output.write(chunk, 0, n)
                                    output.flush()
                                }
                                peer.close()
                            } catch (_: Exception) {
                            } finally {
                                retired.addAndGet(threads.getThreadAllocatedBytes(Thread.currentThread().id))
                                retiredCpu.addAndGet(threads.getThreadCpuTime(Thread.currentThread().id))
                            }
                        }
                    }
                }
                port = server.localPort
                stop = { server.close() }
            }
            val cell = "server=${if (oursServer) "ours" else "jsse"} client=${if (oursClient) "ours" else "jsse"}"
            try {
                repeat(2) { session(port, 300, 64) } // warm
                repeat(rounds) {
                    for (size in intArrayOf(64, 16 * 1024).filter { wants("echo") }) {
                        val trips = if (size == 64) 3000 else 1500
                        val samples = LongArray(trips)
                        val a0 = allocated()
                        val c0 = cpu()
                        val t0 = System.nanoTime()
                        session(port, trips, size, samples)
                        report("$cell echo$size", samples, (allocated() - a0) / trips, System.nanoTime() - t0, cpu() - c0)
                    }
                    for (full in booleanArrayOf(true, false).filter { wants(if (it) "full" else "resumed") }) {
                        val n = 300
                        val samples = LongArray(n)
                        if (!full) session(port, 1, 1) // seed a ticket
                        val a0 = allocated()
                        val before = byThread()
                        val c0 = cpu()
                        val t0 = System.nanoTime()
                        for (i in 0 until n) {
                            if (full) dropSessions()
                            val s = System.nanoTime()
                            session(port, 1, 1)
                            samples[i] = System.nanoTime() - s
                        }
                        report(
                            "$cell ${if (full) "hsFull" else "hsResumed"}",
                            samples,
                            (allocated() - a0) / n,
                            System.nanoTime() - t0,
                            cpu() - c0,
                        )
                        if (System.getenv("BENCH_THREADS") != null) {
                            val after = byThread()
                            println(
                                "THREADS " +
                                    after
                                        .map { (k, v) ->
                                            k to (v - (before[k] ?: 0)) / n
                                        }.filter { it.second > 500 }
                                        .sortedByDescending { it.second }
                                        .joinToString { "${it.first}=${it.second}" },
                            )
                        }
                    }
                }
            } finally {
                stop()
            }
        }

    /** One connection: [trips] echoes of [size] bytes, each timed into [samples] when given. */
    private suspend fun session(
        port: Int,
        trips: Int,
        size: Int,
        samples: LongArray? = null,
    ) {
        if (oursClient) {
            connectTcp(Dial("127.0.0.1", port), clientConfig) {
                val socket = this
                val message = BufferFactory.managed().allocate(size.bytes)
                repeat(trips) { i ->
                    val t0 = System.nanoTime()
                    message.resetForWrite()
                    repeat(size) { message.writeByte(7) }
                    message.resetForRead()
                    socket.writeAll(message)
                    var back = 0
                    while (back < size) {
                        val b = socket.readCopyOrNull(Deadline.Within(20.seconds)) ?: error("the echo ended")
                        back += b.remaining()
                        b.freeIfNeeded()
                    }
                    if (samples != null) samples[i] = System.nanoTime() - t0
                }
            }.orReturn { error("no connection: $it") }
        } else {
            val socket = trustAll.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
            socket.tcpNoDelay = true
            socket.use {
                val out = it.outputStream
                val input = it.inputStream
                val message = ByteArray(size) { 7 }
                val back = ByteArray(size)
                repeat(trips) { i ->
                    val t0 = System.nanoTime()
                    out.write(message)
                    out.flush()
                    var n = 0
                    while (n < size) {
                        val r = input.read(back, n, size - n)
                        check(r >= 0) { "the echo ended" }
                        n += r
                    }
                    if (samples != null) samples[i] = System.nanoTime() - t0
                }
            }
        }
    }
}
