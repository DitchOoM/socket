package com.ditchoom.soak

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * Small one-process reproductions of what a soak run flagged, each on its own: `Repro <name>`.
 *  - quic-many: rounds of many concurrent short echo streams on one connection; every echo must come back whole.
 *  - reset-on-accept: clients that reset the connection the moment it is made (a socket closed with linger 0) must not end the server
 *    or the connections it already serves.
 *  - listener-close: connections accepted before TcpListener.close() must keep working after it, on TCP and TLS.
 *  - read-deadline: a read given 1.5 s on a TLS link whose peer says nothing, and the same on TCP.
 */
object Repro {
    @JvmStatic
    fun main(args: Array<String>) {
        val certDir = File(System.getProperty("soak.certDir", "quic-quiche/testcerts"))
        when (args.firstOrNull()) {
            "read-deadline" -> runBlocking { readDeadline(certDir) }
            "quic-many" -> runBlocking { quicMany() }
            "reset-on-accept" -> runBlocking { resetOnAccept() }
            "listener-close" -> runBlocking { listenerClose(certDir) }
            else -> println("usage: Repro read-deadline | quic-many (needs a SoakServer running)")
        }
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }

    private suspend fun quicMany() {
        val side = QuicSide("quic", System.getProperty("soak.quic", "39103").toInt(), Memory("quic"))
        repeat(30) { side.manyStreams() }
        println("quic-many done: failures=${Failures.total()} ${Failures.summary()} streams=${Stats.get("cli.quic.streams")}")
    }

    private suspend fun resetOnAccept() {
        val server =
            tcpOwner
                .bindTcp(
                    BindTo.loopback(LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    config = TransportConfig.Default,
                ).getOrElse { error("bind $it") }
        var serveEnded: Throwable? = null
        val serving =
            kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                try {
                    server.serve { serveLink(this, "repro", TcpEnder(this)) }
                } catch (t: Throwable) {
                    serveEnded = t
                }
            }
        val cfg = TransportConfig.Default
        val keeper =
            tcpOwner
                .connectTcp(
                    Dial("127.0.0.1", server.port),
                    ClientTls.Plaintext,
                    config = cfg,
                ).getOrElse { error("connect $it") }
        val first = exchange(keeper, "repro", 1, Plan.ECHO, frames = 1, maxLen = 100, sendBye = true, expectEcho = true)
        println("before: keeper echoed=${first.echoed} bye=${first.byeEchoed}")
        if (System.getProperty("soak.useLib") != null) {
            val how = System.getProperty("soak.useLib")
            kotlinx.coroutines.coroutineScope {
                repeat(8) {
                    launch(Dispatchers.Default) {
                        repeat(400) {
                            tcpOwner
                                .connectTcp(
                                    Dial("127.0.0.1", server.port),
                                    ClientTls.Plaintext,
                                    config = cfg.withConnectTimeout(5.seconds),
                                ).fold({ c ->
                                    if (how == "abort") c.abort() else c.close(Shutdown.DEFAULT_WITHIN)
                                }, { })
                        }
                    }
                }
            }
        }
        repeat(if (System.getProperty("soak.useLib") != null) 0 else 3000) {
            java.net.Socket().use { s ->
                s.setSoLinger(true, 0) // close sends a reset
                s.connect(java.net.InetSocketAddress("127.0.0.1", server.port.number))
                if (System.getProperty("soak.withData") == "true") s.getOutputStream().write(ByteArray(40))
            }
        }
        delay(1500)
        val after = buildFrame(T_DATA, 1, 2, 100, 0)
        var res = "write ok"
        keeper.write(after, Deadline.Within(3.seconds)).fold({ }, { res = "write failed $it" })
        var got = "read nothing"
        keeper
            .read(Deadline.Within(3.seconds)) {
                got = "read $remaining bytes"
                skip()
            }.fold({ }, { got = "read failed $it" })
        println("after 3000 resets: keeper $res / $got; serve() ended with: ${serveEnded ?: "still serving"}")
        val newcomer = tcpOwner.connectTcp(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = cfg.withConnectTimeout(3.seconds))
        println("a new client: ${newcomer.fold({ "connected" }, { "failed $it" })}")
        serving.cancel()
    }

    private suspend fun listenerClose(certDir: File) {
        val identity =
            TlsIdentity.Pem(
                BufferFactory.Default.wrap(File(certDir, "cert.crt").readBytes()),
                BufferFactory.Default.wrap(File(certDir, "cert.key").readBytes()),
            )
        for (tls in listOf(false, true)) {
            val observed = System.getProperty("soak.observe") == "true"
            val mem = Memory(if (tls) "tls" else "tcp")
            val serverCfg =
                TransportConfig.Default
                    .let {
                        if (observed) {
                            mem.config(
                                it,
                            )
                        } else {
                            it
                        }
                    }
            val serverTls: ServerTls = if (tls) TlsServerConfig.of(identity) else ServerTls.Plaintext
            val server =
                tcpOwner
                    .bindTcp(
                        BindTo.loopback(LocalPort.Ephemeral),
                        serverTls,
                        config = serverCfg,
                    ).getOrElse { error("bind $it") }
            val serving =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    server.serve {
                        serveLink(this, "repro", TcpEnder(this))
                    }
                }
            val cfg = TransportConfig.Default
            val clientTls: ClientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
            val clients =
                List(5) { tcpOwner.connectTcp(Dial("127.0.0.1", server.port), clientTls, config = cfg).getOrElse { error("connect $it") } }

            suspend fun roundTrip(
                c: TcpConnection,
                id: Long,
            ): String {
                val r =
                    exchange(
                        c,
                        "repro",
                        id,
                        Plan.ECHO,
                        frames = 1,
                        maxLen = 1000,
                        sendBye = true,
                        expectEcho = true,
                        readUntilEnd = false,
                        ioLimit = kotlin.time.Duration.parseIsoString("PT3S"),
                    )
                return "echoed=${r.echoed} wrote=${why(r.wrote)} read=${why(r.readEnd)}"
            }
            println("tls=$tls before close: " + clients.mapIndexed { i, c -> roundTrip(c, 100L + i) })
            server.stopAccepting()
            delay(1000)
            if (System.getProperty("soak.rebind") == "true") {
                val again = tcpOwner.bindTcp(BindTo.loopback(server.port), serverTls, config = serverCfg).getOrElse { error("rebind $it") }
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { again.serve { serveLink(this, "repro", TcpEnder(this)) } }
                delay(500)
            }
            println(
                "tls=$tls after close: " +
                    clients.mapIndexed { i, c ->
                        val sent = buildFrame(T_DATA, 100L + i, 2, 100, 0)
                        var res = "write ok"
                        c.write(sent, Deadline.Within(kotlin.time.Duration.parseIsoString("PT3S"))).fold({ }, { res = "write failed $it" })
                        var got = "read nothing"
                        c
                            .read(Deadline.Within(kotlin.time.Duration.parseIsoString("PT3S"))) {
                                got = "read $remaining bytes"
                                skip()
                            }.fold({ }, {
                                got =
                                    "read failed $it"
                            })
                        "#$i $res / $got"
                    },
            )
            clients.forEach { it.close(Shutdown.DEFAULT_WITHIN) }
            serving.cancel()
        }
    }

    private suspend fun readDeadline(certDir: File) {
        val identity =
            TlsIdentity.Pem(
                BufferFactory.Default.wrap(File(certDir, "cert.crt").readBytes()),
                BufferFactory.Default.wrap(File(certDir, "cert.key").readBytes()),
            )
        for (tls in listOf(false, true)) {
            val serverTls: ServerTls = if (tls) TlsServerConfig.of(identity) else ServerTls.Plaintext
            val server =
                tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), serverTls, config = TransportConfig.Default).getOrElse {
                    error("bind $it")
                }
            val serving = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { server.serve { delay(30_000) } }
            val connectTimeout = System.getProperty("soak.connectTimeout")?.toLong()?.seconds
            val cfg =
                TransportConfig.Default.let {
                    if (connectTimeout !=
                        null
                    ) {
                        it.withConnectTimeout(connectTimeout)
                    } else {
                        it
                    }
                }
            println("tls=$tls connectTimeout=${cfg.connectTimeout}")
            for (limit in listOf(500, 1500)) {
                connectTcp(Dial("127.0.0.1", server.port), if (tls) TlsConfig.Insecure else ClientTls.Plaintext, config = cfg) {
                    val t0 = System.nanoTime()
                    val r = read(Deadline.Within(limit.milliseconds)) { skip() }
                    println(
                        "tls=$tls read deadline=${limit}ms answered after ${(System.nanoTime() - t0) / 1_000_000} ms: ${r.fold(
                            { "data" },
                            { it.toString() },
                        )}",
                    )
                }.getOrElse { println("connect failed $it") }
            }
            server.stopAccepting()
            serving.cancel()
        }
    }
}
