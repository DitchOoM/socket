@file:OptIn(com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.soak

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

class TcpEnder(
    private val c: TcpConnection,
) : Ender {
    override suspend fun close() = c.close()

    override fun abort() = c.abort()
}

class QuicStreamEnder(
    private val s: QuicStream,
    private val connection: QuicConnection?,
) : Ender {
    override suspend fun close() {
        s.send.closeWrite()
    }

    override fun abort() {
        s.send.reset(QuicAppErrorCode(7))
        s.receive.stop(QuicAppErrorCode(7))
    }

    override suspend fun closeConnectionNow() {
        connection?.close(Shutdown.Immediate)
    }
}

fun quicOptions(): QuicOptions =
    QuicOptions.Default
        .withPeerVerification(PeerVerification.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(8.seconds) as IdleTimeout.After.Made.Ok).timeout)
        .withMigration(MigrationPolicy.Forbidden)
        .withFlowControl(
            FlowControl.Default
                .withInitialMaxData((32L * 1024 * 1024).bytes)
                .withInitialMaxStreamDataBidiLocal((4L * 1024 * 1024).bytes)
                .withInitialMaxStreamDataBidiRemote((4L * 1024 * 1024).bytes),
        ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(100u)))

val ALPN = Alpn("soak")

/**
 * The server process: a TCP, a TLS and two QUIC listeners on loopback (one QUIC listener is never stopped, the other, and the TCP
 * and TLS ones, are stopped and started again every `soak.bounce` seconds with whatever connections are open), and a control
 * port the client process drives the run with. Prints nothing but failures, facts of warning level and the end totals.
 */
object SoakServer {
    private val windows = java.util.Collections.synchronizedList(ArrayList<String>())

    @JvmStatic
    fun main(args: Array<String>) {
        val prop = { k: String, d: String -> System.getProperty("soak.$k", d) }
        val tcpPort = prop("tcp", "39101").toInt()
        val tlsPort = prop("tls", "39102").toInt()
        val quicPort = prop("quic", "39103").toInt()
        val quicBPort = prop("quicb", "39104").toInt()
        val controlPort = prop("control", "39100").toInt()
        val certDir = File(prop("certDir", "quic-quiche/testcerts"))
        val logDir = File(prop("logDir", "."))
        val bounceEvery = prop("bounce", "60").toLong()
        println(
            "server up pid=${ProcessHandle.current().pid()} cpus=${Runtime.getRuntime().availableProcessors()} jdk=${System.getProperty(
                "java.version",
            )}",
        )
        KernelView.portOf = mapOf("tcp" to tcpPort.toString(), "tls" to tlsPort.toString())
        Watchdog.start(File(logDir, "server-hang-threads.txt"))
        Watchtower.start("server", logDir)
        val tcpMem = Memory("tcp")
        val tlsMem = Memory("tls")
        val quicMem = Memory("quic")
        val quicBMem = Memory("quicB")
        val mems = listOf(tcpMem, tlsMem, quicMem, quicBMem)
        val identity =
            TlsIdentity.Pem(
                BufferFactory.Default.wrap(File(certDir, "cert.crt").readBytes()),
                BufferFactory.Default.wrap(File(certDir, "cert.key").readBytes()),
            )
        val quicTls = QuicTlsConfig.of(File(certDir, "cert.crt").path, File(certDir, "cert.key").path)
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            // The owner of the QUIC listeners for the life of the process: each is closed by name (the bounce), and what is left ends with it.
            val quicOwner = CompletableDeferred<ConnectionScope>()
            scope.launch { connectionScope { quicOwner.complete(this).also { awaitCancellation() } } }

            suspend fun bindTcp(
                port: Int,
                mem: Memory,
                tls: Boolean,
            ): TcpListener {
                var tries = 0
                while (true) {
                    // TCP_NODELAY on the server side is off by default: with it a client that resets a connection as it is made takes the whole
                    // listener down (Repro reset-on-accept), which ends every other connection of the run. `-Dsoak.serverNoDelay=true` puts it back.
                    val options =
                        if (System.getProperty("soak.serverNoDelay") ==
                            "true"
                        ) {
                            mem.tcpOptions.withNoDelay()
                        } else {
                            mem.tcpOptions
                        }
                    val cfg = mem.config(TransportConfig.Default)
                    val serverTls: ServerTls = if (tls) TlsServerConfig.of(identity) else ServerTls.Plaintext
                    val bound =
                        tcpOwner.bindTcp(
                            BindTo.loopback(Port(port)),
                            cfg,
                            backlog = (Backlog.AtMost.of(4096) as Backlog.AtMost.Made.Ok).backlog,
                            tls = serverTls,
                            options = options,
                        )
                    var server: TcpListener? = null
                    bound.fold({ server = it }, { Stats.add("bounce.rebind.retries") })
                    server?.let { s ->
                        scope.launch { s.serve { serveLink(this, mem.kind, TcpEnder(this)) } }
                        return s
                    }
                    if (++tries > 100) {
                        Failures.record("BIND", "${mem.kind} could not be bound on $port after $tries tries: $bound")
                        error("not bound")
                    }
                    delay(200)
                }
            }

            suspend fun bindQuic(
                port: Int,
                mem: Memory,
            ): QuicListener {
                var tries = 0
                while (true) {
                    val bound =
                        quicOwner.await().bindQuic(
                            Quiche,
                            BindTo.loopback(Port(port)),
                            ALPN,
                            quicTls,
                            quicOptions(),
                            config = mem.config(),
                        )
                    var l: QuicListener? = null
                    bound.fold({ l = it }, { Stats.add("bounce.rebind.retries") })
                    l?.let { listener ->
                        scope.launch {
                            listener.serve {
                                val connection = this
                                handleStreams {
                                    when (val incoming = this) {
                                        is QuicStream -> serveLink(incoming, mem.kind, QuicStreamEnder(incoming, connection))
                                        is QuicReceiveStream -> {
                                            drain(incoming, 60.seconds)
                                        }
                                    }
                                }
                            }
                        }
                        return listener
                    }
                    if (++tries > 100) {
                        Failures.record("BIND", "${mem.kind} could not be bound on $port after $tries tries")
                        error("not bound")
                    }
                    delay(200)
                }
            }

            var tcp = bindTcp(tcpPort, tcpMem, false)
            var tls = bindTcp(tlsPort, tlsMem, true)
            val quic = bindQuic(quicPort, quicMem)
            var quicB = bindQuic(quicBPort, quicBMem)
            KernelView.requireReadable()
            println("listening tcp=$tcpPort tls=$tlsPort quic=$quicPort quicB=$quicBPort control=$controlPort bounce=${bounceEvery}s")

            if (bounceEvery > 0) {
                scope.launch {
                    var round = 0
                    while (true) {
                        delay(bounceEvery * 1000 / 3)
                        val which = round++ % 3
                        val start = System.currentTimeMillis()
                        val name = listOf("tcp", "tls", "quicB")[which]
                        // the window is written down open BEFORE the listener is closed: what the close does to a connection is never earlier
                        val slot =
                            synchronized(windows) {
                                windows.add("$name $start -")
                                windows.size - 1
                            }
                        when (which) {
                            0 -> {
                                tcp.stopAccepting()
                                delay(300)
                                tcp = bindTcp(tcpPort, tcpMem, false)
                                Stats.add("bounce.tcp")
                            }
                            1 -> {
                                tls.stopAccepting()
                                delay(300)
                                tls = bindTcp(tlsPort, tlsMem, true)
                                Stats.add("bounce.tls")
                            }
                            else -> {
                                quicB.closeAll()
                                delay(300)
                                quicB = bindQuic(quicBPort, quicBMem)
                                Stats.add("bounce.quicB")
                            }
                        }
                        windows[slot] = "$name $start ${System.currentTimeMillis()}"
                    }
                }
            }

            val control = ServerSocket(controlPort, 8, InetAddress.getByName("127.0.0.1"))
            val done = java.util.concurrent.CountDownLatch(1)
            thread(name = "soak-control", isDaemon = true) {
                while (true) {
                    val sock = control.accept()
                    thread(name = "soak-control-conn", isDaemon = true) {
                        sock.use {
                            val input = it.getInputStream().bufferedReader()
                            val out = it.getOutputStream().bufferedWriter()
                            while (true) {
                                val line = input.readLine() ?: break
                                val parts = line.split(' ')
                                when (parts[0]) {
                                    "SNAP" -> {
                                        val label = parts.getOrElse(1) { "x" }
                                        val r = Resources.settled()
                                        val hist = Resources.histogram()
                                        File(logDir, "server-hist-$label.txt").writeText(hist)
                                        val live =
                                            mems.joinToString(
                                                " ",
                                            ) { m -> "${m.kind}.live=${m.tap.live()} ${m.kind}.${m.describe().replace(' ', '/')}" }
                                        out.write(
                                            "${Resources.line(
                                                r,
                                            )} cpuS=${"%.1f".format(Resources.cpuSeconds())} active=${Stats.get("srv.active")} $live " +
                                                "objects=${Resources.objects(hist)} threadGroups=${Resources.threadGroups()}\n",
                                        )
                                    }
                                    "STATS" -> {
                                        for ((k, v) in Stats.all()) out.write("$k=$v\n")
                                        out.write("FAILURES ${Failures.total()} ${Failures.summary()}\n")
                                        for ((k, v) in Failures.details()) v.forEach { d -> out.write("DETAIL $k $d\n") }
                                        out.write("END\n")
                                    }
                                    "CPU" -> out.write("${Resources.cpuSeconds()}\n")
                                    "PID" -> {
                                        Watchtower.peerPid = parts.getOrElse(1) { "-1" }.toLongOrNull() ?: -1
                                        KernelView.otherPid = Watchtower.peerPid
                                        out.write("OK\n")
                                    }
                                    "LIVE" ->
                                        out.write(
                                            "quic=${quicMem.tap.live()} quicB=${quicBMem.tap.live()} dropped=${quicMem.tap.dropped.sum() + quicBMem.tap.dropped.sum()}\n",
                                        )
                                    "BYES" -> {
                                        // handed over and forgotten: the client matches them a phase at a time
                                        val it = ByeLog.ids.iterator()
                                        while (it.hasNext()) {
                                            out.write("${it.next()}\n")
                                            it.remove()
                                        }
                                        out.write("END\n")
                                    }
                                    "BOUNCES" -> {
                                        synchronized(windows) { windows.forEach { w -> out.write("$w\n") } }
                                        out.write("END\n")
                                    }
                                    "JFR" -> {
                                        Watchtower.dumpJfr("server")
                                        out.write("OK\n")
                                    }
                                    "QUIT" -> {
                                        out.write("BYE\n")
                                        out.flush()
                                        done.countDown()
                                        return@thread
                                    }
                                    else -> out.write("? $line\n")
                                }
                                out.flush()
                            }
                        }
                    }
                }
            }
            kotlinx.coroutines.withContext(Dispatchers.IO) { done.await() }
            println("server quitting: failures=${Failures.total()} ${Failures.summary()}")
            for ((k, v) in Stats.all()) println("STAT $k=$v")
            for (m in mems) println("END-LIVE ${m.kind} ${m.tap.live()} ${m.describe()}")
            tcp.stopAccepting()
            tls.stopAccepting()
            quic.closeAll()
            quicB.closeAll()
        }
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }
}
