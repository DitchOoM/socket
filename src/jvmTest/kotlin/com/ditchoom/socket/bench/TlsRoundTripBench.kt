package com.ditchoom.socket.bench

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connect
import com.ditchoom.socket.testServerTlsContext
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.security.Provider
import java.security.Security
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * TLS round trips: a small write echoed back by a JSSE server in this process, one at a time on one connection.
 *
 * Not a test: a `main` run by hand on the jvmTest classpath. Args: `host engine(jsse|conscrypt)
 * warmups trips lines [size]`. One line per `trips` round trips: `engine p50-us p99-us`.
 */
fun main(args: Array<String>) {
    val host = args[0]
    val engine = args[1]
    val warmups = args[2].toInt()
    val trips = args[3].toInt()
    val lines = args[4].toInt()
    val size = args.getOrElse(5) { "64" }.toInt()
    // The server's context is made before Conscrypt is installed, so the server stays JSSE in every cell.
    val server = testServerTlsContext().serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName(host)) as SSLServerSocket
    if (engine == "conscrypt") {
        val provider = Class.forName("org.conscrypt.Conscrypt").getMethod("newProvider").invoke(null) as Provider
        Security.insertProviderAt(provider, 1)
    }
    thread(isDaemon = true, name = "tls-echo") {
        server.accept().use { peer ->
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
        }
    }
    runBlocking {
        ClientSocket
            .connect(host, server.localPort, TransportConfig.Default.withNoDelay().withTls(TlsConfig.Insecure)) {
                val socket = this
                val message = BufferFactory.Default.allocate(size)

                suspend fun trip() {
                    message.resetForWrite()
                    repeat(size) { message.writeByte(7) }
                    message.resetForRead()
                    while (message.hasRemaining()) socket.write(message, Duration.INFINITE)
                    var back = 0
                    while (back < size) {
                        when (val r = socket.read(Duration.INFINITE)) {
                            is ReadResult.Data -> {
                                back += r.buffer.remaining()
                                r.buffer.freeIfNeeded()
                            }
                            else -> error("the echo ended")
                        }
                    }
                }
                repeat(warmups) { trip() }
                repeat(lines) {
                    val samples = LongArray(trips)
                    for (i in 0 until trips) {
                        val t0 = System.nanoTime()
                        trip()
                        samples[i] = System.nanoTime() - t0
                    }
                    samples.sort()
                    println(
                        listOf(
                            engine,
                            "%.1f".format(samples[trips / 2] / 1e3),
                            "%.1f".format(samples[trips * 99 / 100] / 1e3),
                        ).joinToString("\t"),
                    )
                    System.out.flush()
                }
            }.orReturn { error("no connection: $it") }
    }
}
