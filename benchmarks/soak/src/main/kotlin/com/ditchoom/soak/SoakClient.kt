package com.ditchoom.soak

import com.ditchoom.quic.openStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.File
import java.io.PrintWriter
import java.net.Socket
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** The control connection to the server process. */
class Control(
    port: Int,
) {
    private val sock = Socket("127.0.0.1", port)
    private val input: BufferedReader = sock.getInputStream().bufferedReader()
    private val out = PrintWriter(sock.getOutputStream().bufferedWriter(), true)

    @Synchronized
    fun line(cmd: String): String {
        out.println(cmd)
        return input.readLine() ?: "(closed)"
    }

    @Synchronized
    fun lines(cmd: String): List<String> {
        out.println(cmd)
        val all = ArrayList<String>()
        while (true) {
            val l = input.readLine() ?: break
            if (l == "END") break
            all.add(l)
        }
        return all
    }

    fun quit() {
        runCatching { line("QUIT") }
        runCatching { sock.close() }
    }
}

/**
 * The client process and the run's conductor. It opens the long-lived connections, keeps the churn going, and every phase stops the churn,
 * lets what is in flight finish, reads this process's resources and the server's, and starts again. See the README comment in the
 * soak run script for the knobs (system properties `soak.*`).
 */
object SoakClient {
    @Volatile var stopLong = false
    private val paused = MutableStateFlow(true)
    private val inflight = AtomicInteger()
    private val rows = ArrayList<String>()

    /**
     * The library's live QUIC connections, by what its facts said, must be the real number once the churn has stopped: the connections the
     * harness holds open (long-lived and heartbeats) on this side, the same on the server's, and none at the end. A fact the observer's lane
     * dropped makes the count inexact and is said so. Asked again for a few seconds before it is judged, since an end's fact arrives after.
     */
    private suspend fun judgeLive(
        label: String,
        ctl: Control,
        closed: Boolean,
        quicMem: Memory,
        quicBMem: Memory,
    ) {
        var last = ""
        repeat(6) { attempt ->
            val srv = ctl.line("LIVE").split(' ').associate { kv -> kv.substringBefore('=') to kv.substringAfter('=').toLongOrNull() }
            val open = Stats.get("cli.quic.open")
            val openB = Stats.get("cli.quicB.open")
            val want = if (closed) 0L else open
            val wantB = if (closed) 0L else openB
            val exact = quicMem.tap.dropped.sum() + quicBMem.tap.dropped.sum() == 0L && (srv["dropped"] ?: 0L) == 0L
            last =
                "client quic=${quicMem.tap.live()} quicB=${quicBMem.tap.live()} open=$open/$openB, " +
                "server quic=${srv["quic"]} quicB=${srv["quicB"]}, wanted $want/$wantB, facts exact=$exact"
            val good =
                quicMem.tap.live() == want && quicBMem.tap.live() == wantB && srv["quic"] == want && srv["quicB"] == wantB
            if (good || !exact) {
                println("live[$label] $last${if (good) " OK" else " (inexact: facts were dropped)"}")
                rows.add("live[$label] $last${if (good) " OK" else " (inexact)"}")
                return
            }
            if (attempt < 5) delay(2000)
        }
        Failures.record("QUIC_LIVE", "after $label: $last")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val prop = { k: String, d: String -> System.getProperty("soak.$k", d) }
        val logDir = File(prop("logDir", "."))
        val phases = prop("phases", "12").toInt() // after the warm-up phase 0
        val phaseSecs = prop("phaseSecs", "300").toLong()
        val quiesceSecs = prop("quiesceSecs", "30").toLong()
        val nTcp = prop("longTcp", "70").toInt()
        val nTls = prop("longTls", "60").toInt()
        val nQuic = prop("longQuic", "70").toInt()
        val think = prop("think", "300").toInt()
        val tcpRate = prop("tcpRate", "25").toDouble()
        val tlsRate = prop("tlsRate", "12").toDouble()
        val quicRate = prop("quicRate", "6").toDouble()
        val workers = prop("workers", "8").toInt()
        val tcpPort = prop("tcp", "39101").toInt()
        val tlsPort = prop("tls", "39102").toInt()
        val quicPort = prop("quic", "39103").toInt()
        val quicBPort = prop("quicb", "39104").toInt()
        KernelView.portOf = mapOf("tcp" to tcpPort.toString(), "tls" to tlsPort.toString())
        val idleSecs = prop("idleSecs", "60").toLong()
        println(
            "client up pid=${ProcessHandle.current().pid()} cpus=${Runtime.getRuntime().availableProcessors()} jdk=${System.getProperty(
                "java.version",
            )} phases=1+$phases x ${phaseSecs}s long=$nTcp/$nTls/$nQuic think=$think rates=$tcpRate/$tlsRate/$quicRate",
        )
        KernelView.requireReadable()
        Watchdog.start(File(logDir, "client-hang-threads.txt"))
        Watchtower.start("client", logDir)
        Watchtower.peerPid = prop("serverPid", "-1").toLong()
        val tcpMem = Memory("tcp")
        val tlsMem = Memory("tls")
        val quicMem = Memory("quic")
        val quicBMem = Memory("quicB")
        val mems = listOf(tcpMem, tlsMem, quicMem, quicBMem)
        val tcp = TcpSide("tcp", tcpPort, tcpMem, false)
        val tls = TcpSide("tls", tlsPort, tlsMem, true)
        val quic = QuicSide("quic", quicPort, quicMem)
        val quicB = QuicSide("quicB", quicBPort, quicBMem)
        var control: Control? = null
        repeat(60) {
            if (control == null) {
                control = runCatching { Control(prop("control", "39100").toInt()) }.getOrNull()
                if (control == null) Thread.sleep(500)
            }
        }
        val ctl = control ?: error("no control connection to the server")
        ctl.line("PID ${ProcessHandle.current().pid()}")
        val started = System.currentTimeMillis()
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val alive =
                java.util.concurrent.atomic
                    .AtomicBoolean(true)
            val longJobs = ArrayList<Job>()

            // ---- long-lived connections -------------------------------------------------------------
            fun longTcp(
                side: TcpSide,
                idx: Int,
            ) = scope.launch {
                delay(ThreadLocalRandom.current().nextLong(0, 4000))
                while (!stopLong) {
                    val c = side.dial()
                    if (c == null) {
                        delay(1000)
                        continue
                    }
                    val id = nextConn(side.kind)
                    val r =
                        exchange(
                            c,
                            side.kind,
                            id,
                            Plan.ECHO,
                            flags = F_EXPECT_BYE,
                            frames = Int.MAX_VALUE,
                            thinkMs = think,
                            window =
                                1 + (idx % 3),
                            sendBye = true,
                            expectEcho = true,
                            stop = { stopLong },
                            ioLimit = 60.seconds,
                        )
                    if (r.byeEchoed) {
                        ByeSent.entries.add(ByeSent.Entry(side.kind, id, System.currentTimeMillis()))
                    } else if (!stopLong && !r.helloEchoed && r.echoed == 0) {
                        Suspects.add(side.kind, "long-lived #$idx conn=$id never started: wrote=${r.wrote} read=${r.readEnd}")
                    } else if (!stopLong) {
                        Failures.record(
                            "LONG_LIVED_LOST",
                            "${side.kind} #$idx conn=$id after ${r.framesSent} frames: wrote=${r.wrote} read=${r.readEnd}",
                        )
                        Stats.add("cli.${side.kind}.longLost")
                    }
                    runCatching { deadlined("${side.kind} long close", 15.seconds) { c.close() } }
                    if (!stopLong) delay(1000)
                }
            }

            fun longQuic(idx: Int) =
                scope.launch {
                    delay(ThreadLocalRandom.current().nextLong(0, 6000))
                    while (!stopLong) {
                        quic.connected(held = true) {
                            val conn = this
                            kotlinx.coroutines.coroutineScope {
                                launch {
                                    val s = conn.openStreamOrNull(quic.kind) ?: return@launch
                                    val id = nextConn(quic.kind)
                                    val r =
                                        exchange(
                                            s,
                                            quic.kind,
                                            id,
                                            Plan.ECHO,
                                            flags = F_EXPECT_BYE,
                                            frames = Int.MAX_VALUE,
                                            thinkMs = think,
                                            window = 1 + (idx % 3),
                                            sendBye = true,
                                            expectEcho = true,
                                            stop = { stopLong },
                                            ioLimit = 60.seconds,
                                        )
                                    if (r.byeEchoed) {
                                        ByeSent.entries.add(ByeSent.Entry(quic.kind, id, System.currentTimeMillis()))
                                    } else if (!stopLong) {
                                        Failures.record(
                                            "LONG_LIVED_LOST",
                                            "quic #$idx stream conn=$id after ${r.framesSent} frames: wrote=${r.wrote} read=${r.readEnd}",
                                        )
                                        Stats.add("cli.quic.longLost")
                                    }
                                    runCatching { s.send.finish() }
                                }
                                launch {
                                    while (!stopLong && conn.life() is com.ditchoom.quic.QuicConnectionLife.Open) {
                                        delay(ThreadLocalRandom.current().nextLong(300, 2500))
                                        if (stopLong) break
                                        with(quic) { conn.echoStream() }
                                    }
                                }
                            }
                        }
                        if (!stopLong) delay(1000)
                    }
                }

            // ---- churn -------------------------------------------------------------------------------
            fun churn(
                name: String,
                rate: Double,
                list: List<Pair<Int, Pair<String, suspend () -> Unit>>>,
                count: Int,
            ) {
                val limiter = RateLimiter(rate)
                val total = list.sumOf { it.first }
                repeat(count) {
                    scope.launch {
                        while (alive.get()) {
                            paused.first { !it }
                            limiter.acquire()
                            inflight.incrementAndGet()
                            if (paused.value) {
                                inflight.decrementAndGet()
                                continue
                            }
                            try {
                                var pick = ThreadLocalRandom.current().nextInt(total)
                                val sc =
                                    list
                                        .first {
                                            pick -= it.first
                                            pick < 0
                                        }.second
                                scenario("$name.${sc.first}", limit = 90.seconds) { sc.second() }
                            } finally {
                                inflight.decrementAndGet()
                            }
                        }
                    }
                }
            }
            churn("tcp", tcpRate, tcp.scenarios, workers)
            churn("tls", tlsRate, tls.scenarios, maxOf(2, workers / 2))
            churn("quic", quicRate, quic.scenarios, maxOf(2, workers / 2))
            churn(
                "quicB",
                quicRate / 2,
                quicB.scenarios.filter { it.second.first in setOf("manyStreams", "unreadAtEnd", "cancelledConnect") },
                2,
            )

            repeat(prop("heartbeats", "4").toInt()) { i ->
                longJobs.add(
                    scope.launch {
                        delay(2000L + 700 * i)
                        quic.heartbeat(i) { stopLong }
                    },
                )
            }
            repeat(nTcp) { longJobs.add(longTcp(tcp, it)) }
            repeat(nTls) { longJobs.add(longTcp(tls, it)) }
            repeat(nQuic) { longJobs.add(longQuic(it)) }

            // ---- phases ------------------------------------------------------------------------------
            val netstat = {
                runCatching {
                    val text =
                        ProcessBuilder(
                            "netstat",
                            "-an",
                            "-p",
                            "tcp",
                        ).redirectErrorStream(true).start().inputStream.bufferedReader().readText()
                    val ours = text.lineSequence().filter { l -> listOf(tcpPort, tlsPort).any { l.contains(".$it ") } }
                    "tw=${text.lineSequence().count {
                        it.contains(
                            "TIME_WAIT",
                        )
                    }} twOurs=${ours.count {
                        it.contains(
                            "TIME_WAIT",
                        )
                    }} est=${ours.count {
                        it.contains(
                            "ESTABLISHED",
                        )
                    }} closeWait=${ours.count { it.contains("CLOSE_WAIT") }} finWait=${ours.count { it.contains("FIN_WAIT") }}"
                }.getOrDefault("netstat?")
            }

            suspend fun snapshot(label: String) {
                val own = Resources.settled()
                val hist = Resources.histogram()
                File(logDir, "client-hist-$label.txt").writeText(hist)
                val live = mems.joinToString(" ") { m -> "${m.kind}.live=${m.tap.live()} ${m.kind}.${m.describe().replace(' ', '/')}" }
                val open = "quic.open=${Stats.get("cli.quic.open")} quicB.open=${Stats.get("cli.quicB.open")}"
                val clientLine = "client[$label] ${Resources.line(
                    own,
                )} $open cpuS=${"%.1f".format(
                    Resources.cpuSeconds(),
                )} $live objects=${Resources.objects(hist)} threadGroups=${Resources.threadGroups()}"
                val serverLine = "server[$label] ${ctl.line("SNAP $label")}"
                val net = "net[$label] ${netstat()} failures=${Failures.total()} srvFailuresSeen=see-final"
                judgeLive(label, ctl, label == "closed", quicMem, quicBMem)
                ByeLedger.verify(ctl, System.currentTimeMillis() - 25_000)
                for (l in listOf(clientLine, serverLine, net)) {
                    println(l)
                    rows.add(l)
                }
                File(logDir, "phases.txt").writeText(rows.joinToString("\n") + "\n")
            }

            suspend fun quiesce(): Boolean {
                paused.value = true
                val t0 = System.nanoTime()
                while (inflight.get() > 0 && (System.nanoTime() - t0) < 90_000_000_000L) delay(200)
                val left = inflight.get()
                if (left > 0) {
                    Failures.record("QUIESCE", "$left churn scenarios still running 90 s after the churn stopped")
                    File(logDir, "client-quiesce-threads.txt").writeText(threadDump())
                }
                return left == 0
            }

            delay(8000) // long-lived connections come up
            for (phase in 0..phases) {
                val label = "p${phase.toString().padStart(2, '0')}"
                paused.value = false
                val phaseEnd = System.nanoTime() + (phaseSecs - quiesceSecs) * 1_000_000_000L
                var tick = 0
                while (System.nanoTime() < phaseEnd) {
                    delay(15_000)
                    if (++tick % 4 == 0) {
                        println(
                            "progress ${stamp()} $label sent=${Stats.get(
                                "cli.tcp.sent",
                            )}/${Stats.get("cli.tls.sent")}/${Stats.get("cli.quic.sent")} " +
                                "echoed=${Stats.get(
                                    "cli.tcp.echoed",
                                )}/${Stats.get("cli.tls.echoed")}/${Stats.get("cli.quic.echoed")} failures=${Failures.total()} " +
                                "inflight=${inflight.get()} watched=${Watchdog.live()} cpuS=${"%.0f".format(Resources.cpuSeconds())}",
                        )
                    }
                }
                quiesce()
                delay(quiesceSecs * 1000 / 3)
                snapshot(label)
                delay(1000)
            }

            // ---- the end: long-lived end gracefully, everything closed, idle CPU --------------------
            println("ending: long-lived connections end gracefully ${stamp()}")
            paused.value = true
            stopLong = true
            val t0 = System.nanoTime()
            val joined =
                kotlinx.coroutines.withTimeoutOrNull(120_000) {
                    longJobs.joinAll()
                    true
                } ?: false
            if (!joined) {
                Failures.record(
                    "SHUTDOWN",
                    "long-lived connections did not all end within 120 s of the stop: ${longJobs.count { it.isActive }} still running",
                )
            }
            println("long-lived ended in ${(System.nanoTime() - t0) / 1_000_000} ms, joined=$joined")
            quiesce()
            delay(15_000)
            snapshot("closed")
            val cpu0 = Resources.cpuSeconds()
            val srvCpu0 = ctl.line("CPU").toDouble()
            delay(idleSecs * 1000)
            val cpu1 = Resources.cpuSeconds()
            val srvCpu1 = ctl.line("CPU").toDouble()
            val idle =
                "idle CPU over ${idleSecs}s with nothing open: client %.2f s (%.1f%% of one core), server %.2f s (%.1f%%)".format(
                    cpu1 - cpu0,
                    (cpu1 - cpu0) * 100 / idleSecs,
                    srvCpu1 - srvCpu0,
                    (srvCpu1 - srvCpu0) * 100 / idleSecs,
                )
            println(idle)
            rows.add(idle)
            alive.set(false)
            scope.coroutineContext[Job]?.cancel()
            finish(logDir, ctl, rows, started, tcpPort)
            if (prop("jfr", "true") == "true") {
                ctl.line("JFR")
                Watchtower.dumpJfr("client")
            }
        }
        ctl.quit()
        System.out.flush()
        Runtime.getRuntime().halt(if (Failures.total() == 0L && serverFailuresSeen == 0L) 0 else 2)
    }

    private fun finish(
        logDir: File,
        ctl: Control,
        rows: List<String>,
        started: Long,
        tcpPort: Int,
    ) {
        val out = StringBuilder()

        fun p(s: String) {
            println(s)
            out.appendLine(s)
        }
        p("==== SUMMARY ${stamp()} wall=${(System.currentTimeMillis() - started) / 1000}s")
        val serverStats = ctl.lines("STATS")
        File(logDir, "server-stats.txt").writeText(serverStats.joinToString("\n") + "\n")
        File(logDir, "client-stats.txt").writeText(Stats.all().entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
        // graceful ends: every one the client made and was told reached the server whole must be in the server's list, unless a listener was stopped around it
        ByeLedger.verify(ctl, Long.MAX_VALUE)
        val missingTotal = ByeLedger.missingNearBounce + ByeLedger.unexplained
        p(
            "graceful ends sent by the client and verified whole by the server: ${ByeLedger.verified} of ${ByeLedger.sent}; missing $missingTotal, of which near a listener restart ${ByeLedger.missingNearBounce}, unexplained ${ByeLedger.unexplained}",
        )
        ByeLedger.unexplainedDetails.forEach { p("  UNEXPLAINED-MISSING-BYE $it") }
        if (ByeLedger.unexplained > 0) {
            Failures.record("LOST_BYE", "${ByeLedger.unexplained} graceful ends the client completed never arrived whole at the server")
        }
        val srvFailLine = serverStats.firstOrNull { it.startsWith("FAILURES") } ?: "FAILURES ?"
        val windows = ByeLedger.windows
        // connects that failed
        val refusedOutside =
            ConnectLog.entries.filter { e ->
                val slack = if (e.kind.startsWith("quic")) 15000 else 4000
                windows.none { w -> w.kind == e.kind && e.atMs in (w.startMs - slack)..saturatingPlus(w.endMs, slack.toLong()) }
            }
        p("connects that failed: ${ConnectLog.entries.size}, outside any listener restart: ${refusedOutside.size}")
        refusedOutside.take(20).forEach { p("  CONNECT-FAILED-OUTSIDE-BOUNCE ${it.kind} ${it.text}") }
        if (refusedOutside.isNotEmpty()) {
            Failures.record(
                "CONNECT_OUTSIDE_BOUNCE",
                "${refusedOutside.size} connects failed with no listener restart near them",
            )
        }
        val suspectsKept =
            Suspects.entries.filter { s ->
                windows.none { w -> w.kind == s.kind && s.atMs in (w.startMs - 8000)..saturatingPlus(w.endMs, 8000) }
            }
        p("connections that never got going: ${Suspects.entries.size}, of which with no listener restart near: ${suspectsKept.size}")
        suspectsKept.take(20).forEach { p("  NEVER-STARTED-OUTSIDE-BOUNCE ${it.kind} ${it.text}") }
        if (suspectsKept.isNotEmpty()) {
            Failures.record(
                "NEVER_STARTED",
                "${suspectsKept.size} connections never got going with no listener restart near them: ${suspectsKept.first().text}",
            )
        }
        p("listener restarts: ${windows.groupingBy { it.kind }.eachCount()}")
        // judged last: every failure of the run is recorded by now
        p("client failures: ${Failures.total()} ${Failures.summary()}")
        p("server failures: $srvFailLine")
        for ((k, v) in Failures.details()) v.forEach { p("  CLIENT-FAIL $k $it") }
        serverStats.filter { it.startsWith("DETAIL") }.forEach { p("  SERVER-FAIL ${it.removePrefix("DETAIL ")}") }
        p("expected outcomes, counted and named, not failures: ${Expected.all()}")
        val serverFailures =
            srvFailLine
                .removePrefix("FAILURES")
                .trim()
                .substringBefore(' ')
                .toLongOrNull() ?: -1L
        serverFailuresSeen = serverFailures
        val verdict = if (Failures.total() == 0L && serverFailures == 0L) "PASS" else "FAIL"
        p(
            "VERDICT: $verdict. client failures by kind: ${Failures.summary()}; server failures: ${srvFailLine.removePrefix(
                "FAILURES",
            ).trim()}; expected outcomes by kind: ${Expected.all()}",
        )
        p("---- phases")
        rows.forEach { p(it) }
        p("---- client stats")
        Stats.all().forEach { (k, v) -> p("  $k=$v") }
        p("---- server stats")
        serverStats.filter { it.contains('=') && !it.startsWith("DETAIL") && !it.startsWith("FAILURES") }.forEach { p("  $it") }
        p("TOTAL FAILURES: client ${Failures.total()} server $srvFailLine")
        File(logDir, "summary.txt").writeText(out.toString())
    }
}

/** The server's failure count as the end of the run read it; -1 when it could not be read, which is not a pass. */
@Volatile
var serverFailuresSeen = -1L

suspend fun com.ditchoom.quic.QuicConnection.openStreamOrNull(kind: String): com.ditchoom.quic.QuicStream? {
    var s: com.ditchoom.quic.QuicStream? = null
    openStream().fold({ s = it }, { Stats.add("cli.$kind.openFailed.${it::class.simpleName}") })
    return s
}
