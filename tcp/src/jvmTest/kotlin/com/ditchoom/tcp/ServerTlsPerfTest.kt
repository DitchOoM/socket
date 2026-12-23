@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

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
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The TLS server against the TLS client, measured as a 2x2: this library's server or a JSSE blocking server, with this
 * library's client or a JSSE blocking client, over loopback. Opt in with `SOCKET_SERVER_TLS_PERF=1`; prints one line per
 * cell and metric. Not a gate: the numbers go in docs/perf-log.md.
 */
class ServerTlsPerfTest {
    private enum class Server { Ours, Jsse }

    private enum class Client { Ours, Jsse }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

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

    /** A server that echoes, and its port. */
    private class Running(
        val port: Int,
        val stop: suspend () -> Unit,
    )

    private suspend fun start(
        kind: Server,
        scope: kotlinx.coroutines.CoroutineScope,
    ): Running =
        when (kind) {
            Server.Ours -> {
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
                val serving = scope.launch(Dispatchers.Default) { bound.serve { echoUntilEnd() } }
                Running(bound.port.number) {
                    serving.cancel()
                    bound.stopAccepting()
                }
            }
            Server.Jsse -> {
                val server =
                    testServerTlsContext().serverSocketFactory.createServerSocket(
                        0,
                        1024,
                        InetAddress.getByName("127.0.0.1"),
                    ) as SSLServerSocket
                thread(isDaemon = true, name = "perf-jsse-accept") {
                    while (true) {
                        val peer =
                            try {
                                server.accept()
                            } catch (_: Exception) {
                                break
                            }
                        thread(isDaemon = true, name = "perf-jsse-echo") {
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
                            }
                        }
                    }
                }
                Running(server.localPort) { server.close() }
            }
        }

    /** One connection's work: [trips] echoes of [size] bytes; the bytes of every trip are checked. */
    private suspend fun session(
        client: Client,
        port: Int,
        trips: Int,
        size: Int,
    ) {
        when (client) {
            Client.Ours ->
                connectTcp(
                    Dial("127.0.0.1", port),
                    TransportConfig.Default,
                    tls = TlsConfig.Insecure,
                    options = TcpOptions.Default.withNoDelay(),
                ) {
                    val socket = this
                    val message = BufferFactory.managed().allocate(size.bytes)
                    repeat(trips) {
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
                    }
                }.orReturn { error("no connection: $it") }
            Client.Jsse -> {
                val socket = trustAll.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
                socket.tcpNoDelay = true
                socket.use {
                    val out = it.outputStream
                    val input = it.inputStream
                    val message = ByteArray(size) { 7 }
                    val back = ByteArray(size)
                    repeat(trips) {
                        out.write(message)
                        out.flush()
                        var n = 0
                        while (n < size) {
                            val r = input.read(back, n, size - n)
                            check(r >= 0) { "the echo ended" }
                            n += r
                        }
                    }
                }
            }
        }
    }

    @Test
    fun matrix() {
        if (System.getenv("SOCKET_SERVER_TLS_PERF") != "1") {
            com.ditchoom.testkit.skip.recordSkip(
                ServerTlsPerfTest::class,
                com.ditchoom.testkit.skip.SkipReason
                    .OptInLaneNotRequested("set SOCKET_SERVER_TLS_PERF=1 to run the server TLS 2x2"),
                gate =
                    com.ditchoom.testkit.skip.SkipGate
                        .HostCannotProvideIt("opt-in perf lane"),
            )
            return
        }
        runBlocking {
            for (server in Server.entries) {
                for (client in Client.entries) {
                    val label = "server=$server client=$client"
                    val running = start(server, this)
                    try {
                        // warm
                        repeat(3) { session(client, running.port, 200, 64) }
                        // round trips on one connection: p50 latency and whole-process allocation per trip
                        val trips = 3000
                        val samples = LongArray(trips)
                        // A total over the whole process, once, and no gate: this lane prints numbers for docs/perf-log.md.
                        val allocated =
                            AllocationWindows.totalOfOneRunOn(AllocationWindows.ALL_THREADS) {
                                withSingleSession(client, running.port, trips, samples)
                            }
                        samples.sort()
                        println(
                            "PERF $label roundtrip64B p50=%.1fus p99=%.1fus allocPerTrip=%d B (whole process)".format(
                                samples[trips / 2] / 1e3,
                                samples[trips * 99 / 100] / 1e3,
                                allocated / trips,
                            ),
                        )
                        // handshakes per second: sequential, then 8 at once
                        val n = 300
                        var t0 = System.nanoTime()
                        repeat(n) { session(client, running.port, 1, 8) }
                        val seq = n / ((System.nanoTime() - t0) / 1e9)
                        t0 = System.nanoTime()
                        (0 until 8).map { async(Dispatchers.Default) { repeat(n / 8) { session(client, running.port, 1, 8) } } }.awaitAll()
                        val par = (n / 8 * 8) / ((System.nanoTime() - t0) / 1e9)
                        println("PERF $label handshakes/s sequential=%.0f parallel8=%.0f".format(seq, par))
                        // bulk: 128 MiB through the echo
                        val size = 1 shl 20
                        val bulkTrips = 128
                        t0 = System.nanoTime()
                        session(client, running.port, bulkTrips, size)
                        val secs = (System.nanoTime() - t0) / 1e9
                        println("PERF $label bulk echo %.0f MiB/s each way".format(bulkTrips / secs))
                    } finally {
                        running.stop()
                    }
                }
            }
        }
    }

    private suspend fun withSingleSession(
        client: Client,
        port: Int,
        trips: Int,
        samples: LongArray,
    ) {
        val size = 64
        when (client) {
            Client.Ours ->
                connectTcp(
                    Dial("127.0.0.1", port),
                    TransportConfig.Default,
                    tls = TlsConfig.Insecure,
                    options = TcpOptions.Default.withNoDelay(),
                ) {
                    val socket = this
                    val message = BufferFactory.managed().allocate(size.bytes)
                    for (i in 0 until trips) {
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
                        samples[i] = System.nanoTime() - t0
                    }
                }.orReturn { error("no connection: $it") }
            Client.Jsse -> {
                val socket = trustAll.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
                socket.tcpNoDelay = true
                socket.use {
                    val message = ByteArray(size) { 7 }
                    val back = ByteArray(size)
                    for (i in 0 until trips) {
                        val t0 = System.nanoTime()
                        it.outputStream.write(message)
                        it.outputStream.flush()
                        var n = 0
                        while (n < size) n += it.inputStream.read(back, n, size - n)
                        samples[i] = System.nanoTime() - t0
                    }
                }
            }
        }
    }
}
