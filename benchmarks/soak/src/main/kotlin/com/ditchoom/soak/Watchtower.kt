package com.ditchoom.soak

import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightsDropped
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Catches a stall in the act, from the harness only. Heartbeats (a small echo a second on a connection of their own) say when the
 * QUIC loops stop answering; the loops' own pass counters, read through reflection, say when a loop stops passing. A late heartbeat or
 * a frozen counter, or a [com.ditchoom.quic.QuicTimerLate] fact, starts one capture (at most [MAX_CAPTURES] a run, one per incident):
 * three thread dumps 500 ms apart of this process and of its peer, the loops' counters, the UDP sockets' queues, the load of the
 * machine and the flight recorder's ring. Nothing here runs on a loop.
 */
object Watchtower {
    private const val MAX_CAPTURES = 20
    private const val LATE_MS = 2500L
    private const val SERVER_GAP_MS = 3500L
    private const val INCIDENT_SECS = 45L

    @Volatile private var side = "?"

    @Volatile private var logDir: File = File(".")

    @Volatile var peerPid: Long = -1

    @Volatile private var started = false

    /** Client: heartbeat name to the time its outstanding ping was sent (nanos), or absent when none is out. */
    private val pingOut = ConcurrentHashMap<String, Long>()

    /** Server: heartbeat connection to the time its last ping arrived (nanos). */
    private val pingSeen = ConcurrentHashMap<Long, Long>()
    private val beatsAnswered = AtomicLong()
    private val captures = AtomicInteger()
    private val executor =
        Executors.newCachedThreadPool { r -> Thread(r, "soak-capture").also { it.isDaemon = true } }

    /** Loop passes seen at the last look, by loop index: the time it last changed (nanos) and the value. */
    private val lastPasses = HashMap<Int, Pair<Long, Long>>()

    fun start(
        sideName: String,
        dir: File,
    ) {
        side = sideName
        logDir = dir
        if (started) return
        started = true
        if (System.getProperty("soak.flight") != "false") {
            FlightEvidence.limitBytes(32L * 1024 * 1024)
            FlightEvidence.keep()
        }
        Thread({ watch() }, "soak-tower").also {
            it.isDaemon = true
            it.start()
        }
    }

    private val factFile: java.io.PrintWriter by lazy {
        java.io.PrintWriter(java.io.FileWriter(File(logDir, "facts-$side.log"), true), true)
    }

    /** Every warning fact with its time, in a file of its own. */
    fun factLine(line: String) {
        synchronized(factFile) { factFile.println(line.take(1500)) }
    }

    // ---- heartbeats --------------------------------------------------------------------------------

    fun pingSent(name: String) {
        pingOut[name] = System.nanoTime()
    }

    fun pingAnswered(name: String): Long {
        val sent = pingOut.remove(name) ?: return -1
        beatsAnswered.incrementAndGet()
        val rtt = (System.nanoTime() - sent) / 1_000_000
        Stats.add("hb.$side.answered")
        if (rtt > LATE_MS) {
            Stats.add("hb.$side.slowAnswers")
            println("HEARTBEAT ${stamp()} $name answered after $rtt ms")
        }
        return rtt
    }

    fun heartbeatGone(name: String) {
        pingOut.remove(name)
    }

    /** Server: a ping of heartbeat connection [conn] arrived. */
    fun pingSeen(conn: Long) {
        pingSeen[conn] = System.nanoTime()
    }

    fun pingGone(conn: Long) {
        pingSeen.remove(conn)
    }

    // ---- triggers ------------------------------------------------------------------------------------

    /** A fact or a check says something stalled; the capture happens at most once for the incident, from a thread of its own. */
    fun trigger(why: String) {
        Stats.add("tower.$side.triggers")
        val n = claim() ?: return
        println("CAPTURE ${stamp()} $side #$n: $why")
        executor.execute { runCatching { capture(n, why) }.onFailure { println("CAPTURE ${stamp()} #$n failed: $it") } }
    }

    /** One capture per incident across both processes: a file made at once decides, and a run keeps at most [MAX_CAPTURES]. */
    private fun claim(): Int? {
        val now = System.currentTimeMillis()
        val bucket = now / 1000 / INCIDENT_SECS
        for (b in listOf(bucket - 1, bucket)) {
            val f = File(logDir, "incident-$b")
            if (b != bucket && f.exists() && now - f.lastModified() < INCIDENT_SECS * 1000) return null
        }
        try {
            Files.createFile(File(logDir, "incident-$bucket").toPath())
        } catch (e: FileAlreadyExistsException) {
            return null
        }
        for (n in 1..MAX_CAPTURES) {
            try {
                Files.createDirectory(File(logDir, "cap-%02d".format(n)).toPath())
                captures.incrementAndGet()
                return n
            } catch (e: FileAlreadyExistsException) {
                // taken
            }
        }
        return null
    }

    /** The last two minutes, a second apart: time, open descriptors, passes of each loop. */
    private val ring = java.util.ArrayDeque<String>()
    private val os =
        java.lang.management.ManagementFactory
            .getOperatingSystemMXBean() as com.sun.management.UnixOperatingSystemMXBean

    private fun note() {
        val line = "${stamp()} fds=${os.openFileDescriptorCount} passes=${loopTallies()?.map { it.first } ?: "?"}"
        synchronized(ring) {
            ring.addLast(line)
            while (ring.size > 120) ring.removeFirst()
        }
    }

    private fun ringText(): String = synchronized(ring) { ring.joinToString("\n") }

    private fun watch() {
        var tick = 0L
        while (true) {
            Thread.sleep(250)
            tick++
            if (tick % 4 == 0L) note()
            val now = System.nanoTime()
            for ((name, sent) in pingOut) {
                val late = (now - sent) / 1_000_000
                if (late > LATE_MS) {
                    // asked once: remove so one late ping is one trigger
                    if (pingOut.remove(name, sent)) trigger("heartbeat $name unanswered for $late ms")
                }
            }
            for ((conn, seen) in pingSeen) {
                val gap = (now - seen) / 1_000_000
                if (gap > SERVER_GAP_MS) {
                    if (pingSeen.remove(conn, seen)) trigger("no ping from heartbeat connection $conn for $gap ms")
                }
            }
            if (tick % 4 == 0L) checkLoops(now)
        }
    }

    /** A started loop whose pass counter did not move for [LATE_MS] while connections were live on this side. */
    private fun checkLoops(now: Long) {
        val tallies = loopTallies() ?: return
        val busy = Stats.get("cli.quic.open") > 0 && !SoakClient.stopLong
        tallies.forEachIndexed { i, t ->
            val passes = t.first
            val prev = lastPasses[i]
            if (prev == null || prev.second != passes) {
                lastPasses[i] = now to passes
            } else if (busy && (now - prev.first) / 1_000_000 > LATE_MS) {
                lastPasses[i] = now to passes
                trigger("loop $i passes frozen at $passes for ${(now - prev.first) / 1_000_000} ms")
            }
        }
    }

    // ---- the loops' own counters, through reflection ---------------------------------------------------

    /** (passes, text) of each started client loop of the process's shared sets; null when the library's layout is not found. */
    fun loopTallies(): List<Pair<Long, String>>? =
        runCatching {
            val lane = Class.forName("com.ditchoom.quic.quiche.core.edge.OnSetupLane")
            val laneField = lane.getDeclaredField("lane").also { it.isAccessible = true }
            val instance = laneField.get(null)
            val sharedSets = lane.declaredMethods.first { it.name.startsWith("sharedSets") && it.parameterCount == 0 }
            sharedSets.isAccessible = true
            val sets = sharedSets.invoke(instance) as List<*>
            val out = ArrayList<Pair<Long, String>>()
            for (set in sets) {
                val m = set!!.javaClass.declaredMethods.first { it.name.startsWith("countsOfStarted") && it.parameterCount == 0 }
                m.isAccessible = true
                for (counts in m.invoke(set) as List<*>) {
                    val tally =
                        counts!!
                            .javaClass.methods
                            .first { it.name == "tally" && it.parameterCount == 0 }
                            .invoke(counts)!!
                    val passes =
                        tally.javaClass.methods
                            .first { it.name == "getPasses" }
                            .invoke(tally) as Long
                    out.add(passes to tally.toString())
                }
            }
            out
        }.getOrNull()

    // ---- the capture ---------------------------------------------------------------------------------------

    private fun run(
        timeoutSecs: Long,
        out: File?,
        vararg cmd: String,
    ): String =
        runCatching {
            val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
            if (out != null) pb.redirectOutput(out)
            val p = pb.start()
            val text = if (out == null) p.inputStream.bufferedReader().readText() else ""
            if (!p.waitFor(timeoutSecs, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                "(timed out after ${timeoutSecs}s)"
            } else {
                text
            }
        }.getOrElse { "(failed: $it)" }

    private fun javaBin(tool: String): String = File(System.getProperty("java.home"), "bin/$tool").path

    private fun capture(
        n: Int,
        why: String,
    ) {
        val dir = File(logDir, "cap-%02d".format(n))
        val rounds0 = ArrayList<java.util.concurrent.Future<*>>()
        val t0 = System.nanoTime()
        val own = ProcessHandle.current().pid()
        val pids = listOfNotNull(own, peerPid.takeIf { it > 0 })
        File(dir, "why.txt").writeText("${stamp()} $side: $why\n")
        // what this process shows at once, before any tool is started
        File(dir, "$side-inproc-0.txt").writeText(threadDump())
        File(dir, "$side-counters.txt").writeText(
            buildString {
                appendLine("loops: ${loopTallies()?.joinToString(" | ") { it.second } ?: "unreadable"}")
                appendLine(
                    "stats: ${Stats.all().filterKeys { it.startsWith("cli.quic") || it.startsWith("srv.quic") || it.startsWith("hb.") }}",
                )
                appendLine("pings out: $pingOut seen: ${pingSeen.size}")
                appendLine("failures so far: ${Failures.total()} ${Failures.summary()}")
            },
        )
        File(dir, "$side-ring.txt").writeText(ringText())
        File(dir, "machine-before.txt").writeText(machine())
        File(dir, "udp-$side.txt").writeText(udp(pids))
        // what the processes are doing in native code and the kernel, which the Java dumps cannot say: user and kernel stacks sampled for 3 s
        for (pid in pids) {
            rounds0.add(executor.submit { run(40, null, "sample", "$pid", "3", "10", "-file", File(dir, "sample-$pid.txt").path) })
        }
        // three rounds of dumps 500 ms apart, of both processes, from the tools and from inside
        val rounds = ArrayList<java.util.concurrent.Future<*>>()
        for (round in 1..3) {
            for (pid in pids) {
                rounds.add(
                    executor.submit {
                        run(
                            30,
                            null,
                            javaBin("jcmd"),
                            "$pid",
                            "Thread.dump_to_file",
                            "-format=text",
                            File(dir, "jcmd-$pid-$round.txt").path,
                        )
                        run(30, File(dir, "jstack-$pid-$round.txt"), javaBin("jstack"), "-l", "$pid")
                    },
                )
            }
            if (round < 3) Thread.sleep(500)
        }
        File(dir, "$side-inproc-1.txt").writeText(threadDump())
        rounds.forEach { runCatching { it.get(60, TimeUnit.SECONDS) } }
        rounds0.forEach { runCatching { it.get(60, TimeUnit.SECONDS) } }
        // the flight recorder's ring, for the first few incidents only (its size)
        if (n <= 6) {
            for (pid in pids) {
                run(60, null, javaBin("jcmd"), "$pid", "JFR.dump", "name=soak", "maxage=3m", "filename=${File(dir, "jfr-$pid.jfr").path}")
            }
        }
        File(dir, "$side-flight.txt").writeText(flightText())
        File(dir, "machine-after.txt").writeText(machine())
        File(dir, "udp-$side-after.txt").writeText(udp(pids))
        // and once more 25 s on, from inside, since what ends a stall may be what a later look finds
        Thread.sleep(25_000)
        File(dir, "$side-late-ring.txt").writeText(ringText())
        File(dir, "$side-late-inproc.txt").writeText(threadDump())
        File(dir, "udp-$side-late.txt").writeText(udp(pids))
        File(dir, "done.txt").writeText("took ${(System.nanoTime() - t0) / 1_000_000} ms\n")
    }

    private fun machine(): String =
        buildString {
            appendLine(stamp())
            appendLine(run(10, null, "uptime"))
            appendLine(run(10, null, "sh", "-c", "ps -A -o %cpu= | awk '{s+=\$1} END {print s \"% summed cpu of all processes\"}'"))
            appendLine(run(10, null, "sh", "-c", "ps -A -o pid,nice,%cpu,comm | sort -k3 -nr | head -12"))
        }

    private fun udp(pids: List<Long>): String =
        buildString {
            appendLine(stamp())
            appendLine(
                run(
                    10,
                    null,
                    "sh",
                    "-c",
                    "netstat -an -p udp | head -1; netstat -an -p udp | grep -E '127.0.0.1|\\*' | awk '\$1 != \"\" && (\$2 > 0 || \$3 > 0)'",
                ),
            )
            appendLine(run(10, null, "sh", "-c", "netstat -s -p udp | grep -i -E 'dropped|full|no socket|received|delivered'"))
            for (pid in pids) appendLine(run(15, null, "sh", "-c", "lsof -nP -a -p $pid -i UDP | head -80"))
        }

    private fun flightText(): String =
        runCatching {
            buildString {
                val kept = FlightEvidence.kept()
                appendLine("kept records: ${kept.size}")
                for (r in kept) {
                    when (r) {
                        is BlockedLoop -> appendLine("BLOCKED $r")
                        is EndedLoop -> appendLine("LOOP-ENDED ${r.name} ${r.end} ${r.tally}")
                        is FlightsDropped -> appendLine("DROPPED $r")
                        else -> Unit
                    }
                }
                appendLine("ended connections kept: ${kept.count { it !is BlockedLoop && it !is EndedLoop && it !is FlightsDropped }}")
                // the last of the ended connections' recordings, shortened
                kept.filter { it !is BlockedLoop && it !is EndedLoop && it !is FlightsDropped }.takeLast(8).forEach {
                    appendLine(it.toString().take(3000))
                }
            }
        }.getOrElse { "flight evidence unreadable: $it" }

    /** The end of the run: the flight recorder's whole ring of this process, and of the peer when it is still up. */
    fun dumpJfr(
        label: String,
        pid: Long = ProcessHandle.current().pid(),
    ) {
        run(120, null, javaBin("jcmd"), "$pid", "JFR.dump", "name=soak", "filename=${File(logDir, "jfr-$label.jfr").path}")
    }

    fun footprint(pid: Long): String =
        runCatching {
            val text = run(20, null, "footprint", "-p", "$pid")
            Regex("Footprint:\\s+([0-9.]+)\\s+(KB|MB|GB|B)").find(text)?.let { m ->
                val v = m.groupValues[1].toDouble()
                val mb =
                    when (m.groupValues[2]) {
                        "KB" -> v / 1024
                        "MB" -> v
                        "GB" -> v * 1024
                        else -> v / (1024 * 1024)
                    }
                "%.0f".format(mb)
            } ?: "?"
        }.getOrDefault("?")
}
