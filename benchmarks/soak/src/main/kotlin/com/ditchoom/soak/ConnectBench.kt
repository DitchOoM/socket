package com.ditchoom.soak

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.ServerSocket
import kotlin.time.Duration.Companion.seconds

/**
 * One arm of the connect micro-benchmark: `ConnectBench <n>` prints the median, min and max of n loopback TCP connect+close,
 * n refused TCP connects and n QUIC connect+close (milliseconds), one line each. Run it in a fresh JVM per arm.
 */
object ConnectBench {
    @JvmStatic
    fun main(args: Array<String>) {
        val n = args.firstOrNull()?.toInt() ?: 200
        val certDir = File(System.getProperty("soak.certDir", "quic-quiche/testcerts"))
        runBlocking { run(n, certDir) }
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }

    private fun line(
        name: String,
        samples: List<Double>,
    ) {
        val s = samples.sorted()
        println("%-14s n=%d median=%.2f min=%.2f max=%.2f ms".format(name, s.size, s[s.size / 2], s.first(), s.last()))
    }

    private suspend fun timed(
        n: Int,
        body: suspend () -> Unit,
    ): List<Double> {
        repeat(20) { body() }
        val gap = System.getProperty("bench.gap", "0").toLong()
        return List(n) {
            if (gap > 0) kotlinx.coroutines.delay(gap)
            val t0 = System.nanoTime()
            body()
            (System.nanoTime() - t0) / 1e6
        }
    }

    private suspend fun run(
        n: Int,
        certDir: File,
    ) {
        val cfg = if (System.getProperty("bench.mem") == "true") Memory("bench").config() else TransportConfig.Default
        val scope = CoroutineScope(Dispatchers.Default)
        val server = TcpListener.bind(0, cfg, "127.0.0.1").getOrElse { error("bind $it") }
        val bg = System.getProperty("bench.bg", "0").toInt()
        val hold = java.util.concurrent.CopyOnWriteArrayList<TcpConnection>()
        scope.launch {
            server.serve {
                if (bg > 0 && hold.size < bg) hold.add(this) else close()
            }
        }
        val keep = List(bg) { TcpConnection.connect("127.0.0.1", server.port, cfg).getOrElse { error("bg $it") } }
        println("held ${keep.size}")
        line("tcp.connect", timed(n) { TcpConnection.connect("127.0.0.1", server.port, cfg).getOrElse { error("connect $it") }.close() })
        val par = System.getProperty("bench.par", "1").toInt()
        if (par > 1) {
            val all = java.util.concurrent.ConcurrentLinkedQueue<Double>()
            kotlinx.coroutines.coroutineScope {
                repeat(par) {
                    launch {
                        timed(
                            n / par,
                        ) {
                            TcpConnection
                                .connect(
                                    "127.0.0.1",
                                    server.port,
                                    cfg,
                                ).getOrElse { error("connect $it") }
                                .close()
                        }.forEach { all.add(it) }
                    }
                }
            }
            line("tcp.connect.par", all.toList())
        }

        val closedPort = ServerSocket(0).use { it.localPort }
        line("tcp.refused", timed(n) { TcpConnection.connect("127.0.0.1", closedPort, cfg.withConnectTimeout(5.seconds)) })

        val tls = QuicTlsConfig(certChainPath = File(certDir, "cert.crt").path, privKeyPath = File(certDir, "cert.key").path)
        val ql = QuicListener.bind(Quiche, 0, ALPN, tls, quicOptions(), "127.0.0.1", cfg).getOrElse { error("quic bind $it") }
        scope.launch { ql.serve { handleStreams { } } }
        line(
            "quic.connect",
            timed(n) {
                QuicConnection.connect(Quiche, "127.0.0.1", ql.port, ALPN, quicOptions(), cfg) { }.getOrElse { error("qc $it") }
            },
        )
    }
}
