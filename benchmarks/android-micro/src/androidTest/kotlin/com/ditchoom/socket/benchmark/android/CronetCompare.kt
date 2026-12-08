package com.ditchoom.socket.benchmark.android

import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.socket.quic.QuicSessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The same HTTP workloads through this library and through Cronet, to one server both reach (a stock server, the same
 * protocol for both). One stack and one protocol per process, so each stack's memory is its own: the host script
 * (cronet-compare.sh) runs the stacks interleaved. Runs only when the `host` argument is given.
 *
 * Phases (`phases`, default "lat,bulk,c64,connect"):
 * - `lat`: `GET <small>` back to back on one connection: p50/p99 latency;
 * - `bulk`: `GET <big>` back to back on one connection: MiB/s and CPU ms/MiB;
 * - `c64`: `GET <small>` from 64 coroutines at once on one connection: req/s, CPU µs/req, and the process's Java heap
 *   and native PSS (Debug.getMemoryInfo, dumpsys meminfo's source) sampled mid-window, beside the same before the client;
 * - `connect`: a new connection and its first `GET <small>`, against `coldPort` (a server issuing no session tickets:
 *   a full handshake every time) and `resumePort` (tickets on, idle connections closed: a resumed handshake, 0-RTT where
 *   both sides do it).
 *
 * Stacks: `ours`, `cronet`, `okhttp` (its usual `enqueue` form) and `okhttp-blocking` (`execute` on the caller's thread; lat and
 * bulk only). OkHttp has no HTTP/3 and Cronet's QUIC refuses this server's private CA (see [CompareClients.kt]'s note), so
 * their h3 runs print a `none` line and measure nothing.
 *
 * Every window line carries, next to its speed, the process's CPU per request (or per MiB), its voluntary and involuntary
 * context switches per request (a voluntary switch is a thread that blocked and needs a wake-up), the threads it has and
 * those that ran at least 1% of the window, its PSS at the end, and the battery temperature and thermal status at both ends.
 *
 * Arguments: host, port, coldPort, resumePort, proto (h1|h2|h3), stack, phases, warmupS (3), measureS (10),
 * small (/1k), big (/10m), connects (10), connectKinds (cold,resumed), tls (true; false = cleartext h1 or h2c), tcp (default|loop: this library's JVM TCP transport).
 * Results: lines `CC <stack> <proto> <phase> key=value…` in logcat (tag CronetCompare) and the instrumentation output.
 */
@RunWith(AndroidJUnit4::class)
class CronetCompare {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().context

    private fun arg(
        name: String,
        default: String,
    ): String = args.getString(name, default)

    private val anchorPem: String by lazy {
        context.resources
            .openRawResource(
                context.resources.getIdentifier("bench_test_cert", "raw", context.packageName),
            ).bufferedReader()
            .readText()
    }

    @Test
    fun compare() {
        val host = arg("host", "")
        assumeTrue("no host argument", host.isNotEmpty())
        val proto = Proto.valueOf(arg("proto", "h3").uppercase())
        val stack = arg("stack", "ours")
        require(stack in STACKS) { "stack must be one of $STACKS, was $stack" }
        if (stack == "ours" && proto == Proto.H3) assertJniBackend()
        if (proto == Proto.H3 && stack != "ours") {
            report(
                "CC $stack h3 none " +
                    if (stack == "cronet") {
                        "reason=ERR_QUIC_CERT_ROOT_NOT_KNOWN (a private CA is refused for QUIC; see cronet-compare.sh)"
                    } else {
                        OkHttpCompareClient.unsupported(Proto.H3)
                    },
            )
            return
        }
        val tls = arg("tls", "true").toBooleanStrict()
        val target = CompareTarget(host, arg("port", "9443").toInt(), tls, arg("readBufferSize", "").toIntOrNull())
        val phases = arg("phases", "lat,bulk,c64,connect").split(',').map { it.trim() }
        val window = Window(arg("warmupS", "3").toLong(), arg("measureS", "10").toLong())
        val small = arg("small", "/1k")
        val big = arg("big", "/10m")
        val tag = "$stack ${proto.alpn}${if (tls) "" else "-cleartext"}"
        Runtime.getRuntime().gc()
        val before = readMemory()
        report("CC $tag mem-before $before")

        val open: (CompareTarget) -> CompareClient = { t -> open(stack, proto, t) }
        if (phases.any { it != "connect" }) {
            open(target).use { client ->
                if (client is CronetClient) report("CC $tag version ${client.version}")
                for (phase in phases) {
                    when (phase) {
                        "lat" -> latency(tag, client, 1, window, small, null)
                        "c64" -> latency(tag, client, 64, window, small, before)
                        "bulk" -> bulk(tag, client, window, big)
                    }
                }
            }
        }
        if ("connect" in phases) {
            val n = arg("connects", "10").toInt()
            val kinds = arg("connectKinds", "cold,resumed").split(',')
            if ("cold" in
                kinds
            ) {
                connect(tag, "cold", stack, proto, CompareTarget(host, arg("coldPort", "9445").toInt()), n, small, cold = true)
            }
            if ("resumed" in
                kinds
            ) {
                connect(tag, "resumed", stack, proto, CompareTarget(host, arg("resumePort", "9444").toInt()), n, small, cold = false)
            }
        }
    }

    /** OkHttp's dispatcher limit per host (`okhttpPerHost`, default 64: lifted from its 5). */
    private fun okhttpPerHost(): Int = arg("okhttpPerHost", OkHttpCompareClient.DEFAULT_PER_HOST.toString()).toInt()

    private val thermal by lazy { ThermalProbe(context) }

    private fun open(
        stack: String,
        proto: Proto,
        target: CompareTarget,
    ): CompareClient =
        when (stack) {
            "cronet" -> CronetClient(context, target, proto)
            "okhttp", "okhttp-blocking" ->
                OkHttpCompareClient(
                    target,
                    proto,
                    blocking = stack == "okhttp-blocking",
                    perHost = okhttpPerHost(),
                )
            "ours" ->
                when (proto) {
                    Proto.H1 -> OursH1Client(target)
                    Proto.H2 -> OursH2Client(target)
                    Proto.H3 -> OursH3Client(target, anchorPem)
                }
            else -> error("stack must be one of $STACKS, was $stack")
        }

    private fun latency(
        tag: String,
        client: CompareClient,
        concurrency: Int,
        window: Window,
        path: String,
        before: Mem?,
    ) {
        val run = window.start(sampleMemory = before != null, thermal = thermal)
        val perWorker = MAX_SAMPLES / concurrency
        val samples = Array(concurrency) { LongArray(perWorker) }
        val counts = IntArray(concurrency)
        runBlocking(Dispatchers.Default) {
            repeat(concurrency) { i ->
                launch {
                    while (!run.done()) {
                        val t0 = System.nanoTime()
                        client.get(path)
                        val dt = System.nanoTime() - t0
                        if (run.measuring() && counts[i] < perWorker) samples[i][counts[i]++] = dt
                    }
                }
            }
        }
        val all = LongArray(counts.sum())
        var at = 0
        for (i in 0 until concurrency) {
            samples[i].copyInto(all, at, 0, counts[i])
            at += counts[i]
        }
        all.sort()
        val phase = if (concurrency == 1) "lat" else "c$concurrency"
        val gcs = run.gcs()
        val mem =
            (
                run.memory()?.let {
                    " $it heapDeltaKb=${it.heapKb - before!!.heapKb} nativePssDeltaKb=${it.nativePssKb - before.nativePssKb}"
                }
                    ?: ""
            ) +
                " gcs=$gcs gcPer1kReq=%.2f".format(if (all.isEmpty()) 0.0 else gcs * 1000.0 / all.size) +
                run.ioCalls().let { (r, w) ->
                    " readsPerReq=%.2f writesPerReq=%.2f".format(
                        r.toDouble() / all.size.coerceAtLeast(1),
                        w.toDouble() / all.size.coerceAtLeast(1),
                    )
                } + run.procLine(all.size.toDouble(), "Req")
        report(
            "CC $tag $phase n=%d rps=%.0f p50us=%.1f p99us=%.1f cpuUsPerReq=%.1f%s".format(
                all.size,
                all.size / window.seconds,
                pct(all, 0.50),
                pct(all, 0.99),
                run.cpuMs() * 1000.0 / all.size.coerceAtLeast(1),
                mem,
            ),
        )
    }

    private fun bulk(
        tag: String,
        client: CompareClient,
        window: Window,
        path: String,
    ) {
        val run = window.start(sampleMemory = false, thermal = thermal)
        var bytes = 0L
        var gets = 0
        runBlocking(Dispatchers.Default) {
            while (!run.done()) {
                val n = client.get(path)
                if (run.measuring()) {
                    bytes += n
                    gets++
                }
            }
        }
        val mib = bytes / 1048576.0
        val (reads, writes) = run.ioCalls()
        report(
            "CC $tag bulk gets=%d mibps=%.1f cpuMsPerMib=%.2f readsPerMib=%.1f writesPerMib=%.1f".format(
                gets,
                mib / window.seconds,
                run.cpuMs() / mib.coerceAtLeast(1e-9),
                reads / mib.coerceAtLeast(1e-9),
                writes / mib.coerceAtLeast(1e-9),
            ) + run.procLine(mib, "Mib"),
        )
    }

    /** A new connection and its first response, [n] times after one unmeasured warm-up; close is not timed. */
    private fun connect(
        tag: String,
        kind: String,
        stack: String,
        proto: Proto,
        target: CompareTarget,
        n: Int,
        path: String,
        cold: Boolean,
    ) {
        val times = DoubleArray(n)
        val reused = IntArray(1)
        val connectMs = ArrayList<Double>()
        // The process's CPU inside the timed spans only (a client's construction counts where its time does).
        var cpuMs = 0L
        if (stack.startsWith("okhttp")) {
            // Cold: a new client (new pool, new TLS session cache) per sample, against the server that issues no tickets.
            // Resumed: one client whose idle connections are closed before each sample, so its session cache is reused.
            var shared: OkHttpCompareClient? = null
            for (i in -1 until n) {
                val c0 = Process.getElapsedCpuTime()
                val t0 = System.nanoTime()
                val client =
                    if (cold ||
                        shared == null
                    ) {
                        OkHttpCompareClient(target, proto, blocking = false, perHost = okhttpPerHost())
                    } else {
                        shared
                    }
                if (!cold) {
                    shared = client
                    if (i >= 0) client.dropConnections()
                }
                runBlocking { client.get(path) }
                val dt = (System.nanoTime() - t0) / 1e6
                if (i >= 0) {
                    times[i] = dt
                    cpuMs += Process.getElapsedCpuTime() - c0
                }
                if (cold) client.close()
            }
            shared?.close()
        } else if (stack == "cronet") {
            // Cold: a new engine (no session cache) per sample, its build untimed. Resumed: one engine whose idle
            // connection is gone (server idle close for h2, a 1 s QUIC idle timeout for h3) before each sample.
            var shared: CronetClient? = null
            for (i in -1 until n) {
                val client =
                    if (cold ||
                        shared == null
                    ) {
                        CronetClient(context, target, proto, connectMetrics = true, quicIdleS = 1)
                    } else {
                        shared
                    }
                if (!cold) shared = client
                if (!cold && i >= 0) Thread.sleep(IDLE_WAIT_MS)
                val c0 = Process.getElapsedCpuTime()
                val t0 = System.nanoTime()
                runBlocking { client.get(path) }
                val dt = (System.nanoTime() - t0) / 1e6
                val c1 = Process.getElapsedCpuTime()
                client.awaitMetrics()
                if (i >= 0) {
                    cpuMs += c1 - c0
                    times[i] = dt
                    if (client.lastReused) reused[0]++
                    if (client.lastConnectMs >= 0) connectMs.add(client.lastConnectMs)
                }
                if (cold) client.close()
            }
            shared?.close()
        } else {
            for (i in -1 until n) {
                val c0 = Process.getElapsedCpuTime()
                val t0 = System.nanoTime()
                val client: CompareClient =
                    when (proto) {
                        Proto.H3 -> OursH3Client(target, anchorPem, if (cold) QuicSessionStore.NotKept else QuicSessionStore.Default)
                        Proto.H2 -> OursH2Client(target)
                        Proto.H1 -> OursH1Client(target)
                    }
                runBlocking { client.get(path) }
                val dt = (System.nanoTime() - t0) / 1e6
                val c1 = Process.getElapsedCpuTime()
                client.close()
                if (i >= 0) {
                    times[i] = dt
                    cpuMs += c1 - c0
                }
            }
        }
        times.sort()
        connectMs.sort()
        val cm = if (connectMs.isEmpty()) "" else " cronetConnectP50ms=%.1f".format(connectMs[connectMs.size / 2])
        report(
            "CC $tag connect-$kind n=$n p50ms=%.1f minms=%.1f maxms=%.1f cpuMsPerConnect=%.2f reused=${reused[0]}$cm".format(
                times[n / 2],
                times.first(),
                times.last(),
                cpuMs.toDouble() / n,
            ),
        )
    }

    private fun pct(
        sorted: LongArray,
        q: Double,
    ): Double = if (sorted.isEmpty()) Double.NaN else sorted[(sorted.size * q).toInt().coerceAtMost(sorted.size - 1)] / 1000.0

    private fun report(line: String) {
        Log.i(TAG, line)
        val bundle = Bundle()
        bundle.putString(android.app.Instrumentation.REPORT_KEY_STREAMRESULT, "$line\n")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    }

    /** The process's Java heap in use and its PSS, as dumpsys meminfo reports them. */
    class Mem(
        val heapKb: Long,
        val nativePssKb: Long,
        val dalvikPssKb: Long,
        val totalPssKb: Long,
    ) {
        override fun toString() = "heapKb=$heapKb nativePssKb=$nativePssKb dalvikPssKb=$dalvikPssKb totalPssKb=$totalPssKb"
    }

    private class Window(
        private val warmupS: Long,
        private val measureS: Long,
    ) {
        val seconds: Double get() = measureS.toDouble()

        fun start(
            sampleMemory: Boolean,
            thermal: ThermalProbe,
        ): Run = Run(warmupS, measureS, sampleMemory, thermal)
    }

    /** One phase's clock; a sampler thread reads the process's CPU time at the edges of the measured span. */
    private class Run(
        warmupS: Long,
        private val measureS: Long,
        sampleMemory: Boolean,
        private val thermal: ThermalProbe,
    ) {
        private val startNs = System.nanoTime()
        private val measureFromNs = warmupS * NANOS
        private val endNs = (warmupS + measureS) * NANOS
        private val cpuUsedMs = AtomicLong(0)
        private val gcsInWindow = AtomicLong(0)
        private val readsInWindow = AtomicLong(0)
        private val writesInWindow = AtomicLong(0)

        /** A phase still running 30 s after its window logs every thread's stack once: a hang leaves evidence. */
        private val watchdog =
            thread(isDaemon = true, name = "compare-watchdog") {
                try {
                    Thread.sleep((warmupS + measureS + 30) * 1000)
                } catch (_: InterruptedException) {
                    return@thread
                }
                for ((t, frames) in Thread.getAllStackTraces()) {
                    Log.w(TAG, "STALL thread ${t.name} ${t.state}\n" + frames.joinToString("\n") { "  at $it" })
                }
            }

        @Volatile private var mem: Mem? = null

        @Volatile private var procBefore: ProcSnapshot? = null

        @Volatile private var procAfter: ProcSnapshot? = null

        @Volatile private var endPssKb = -1L

        private val temps = DoubleArray(2)
        private val thermals = IntArray(2)
        private val sampler =
            thread(isDaemon = true, name = "compare-sampler") {
                Thread.sleep(warmupS * 1000)
                val before = Process.getElapsedCpuTime()
                val gcsBefore = gcCount()
                val ioBefore = ioSyscalls()
                procBefore = ProcSnapshot.take()
                temps[0] = thermal.batteryC()
                thermals[0] = thermal.status()
                if (sampleMemory) {
                    Thread.sleep(measureS * 500)
                    // PSS first (what the pages cost now), then the live heap after one collection: without it the
                    // heap figure is whatever garbage the allocator has not collected yet.
                    val pss = readMemory()
                    Runtime.getRuntime().gc()
                    val live = readMemory()
                    mem = Mem(live.heapKb, pss.nativePssKb, pss.dalvikPssKb, pss.totalPssKb)
                    Thread.sleep(measureS * 500)
                } else {
                    Thread.sleep(measureS * 1000)
                }
                cpuUsedMs.set(Process.getElapsedCpuTime() - before)
                val ioAfter = ioSyscalls()
                procAfter = ProcSnapshot.take()
                temps[1] = thermal.batteryC()
                thermals[1] = thermal.status()
                endPssKb = readMemory().totalPssKb
                readsInWindow.set(ioAfter.first - ioBefore.first)
                writesInWindow.set(ioAfter.second - ioBefore.second)
                // The collection forced for the live heap is ours, not the workload's.
                gcsInWindow.set(gcCount() - gcsBefore - if (sampleMemory) 1 else 0)
            }

        private fun elapsed(): Long = System.nanoTime() - startNs

        fun done(): Boolean = elapsed() >= endNs

        fun measuring(): Boolean = elapsed() in measureFromNs..<endNs

        fun cpuMs(): Double {
            sampler.join()
            watchdog.interrupt()
            return cpuUsedMs.get().toDouble()
        }

        /** Collections ART ran during the measured span, the one forced for the heap figure excluded. */
        fun gcs(): Long {
            sampler.join()
            return gcsInWindow.get()
        }

        /** read(2)-family and write(2)-family calls the process made in the measured span (/proc/self/io syscr, syscw). */
        fun ioCalls(): Pair<Long, Long> {
            sampler.join()
            return readsInWindow.get() to writesInWindow.get()
        }

        /**
         * The window's scheduler and thermal figures, as ` key=value` pairs: context switches per [unit] ([perUnit] = how many
         * requests or MiB the window completed), the threads the process has and those that ran at least 1% of the window,
         * its PSS at the end, and the battery temperature and thermal status at the window's start and end.
         */
        fun procLine(
            perUnit: Double,
            unit: String,
        ): String {
            sampler.join()
            val b = procBefore!!
            val a = procAfter!!
            val n = perUnit.coerceAtLeast(1e-9)
            val fmt =
                " csVolPer$unit=%.2f csInvolPer$unit=%.2f threads=%d activeThreads=%d endPssKb=%d" +
                    " tempC0=%.1f tempC1=%.1f thermal0=%d thermal1=%d"
            return fmt
                .format(
                    (a.voluntarySwitches - b.voluntarySwitches) / n,
                    (a.involuntarySwitches - b.involuntarySwitches) / n,
                    a.threads,
                    a.activeSince(b, minTicks = measureS),
                    endPssKb,
                    temps[0],
                    temps[1],
                    thermals[0],
                    thermals[1],
                )
        }

        fun memory(): Mem? {
            sampler.join()
            return mem
        }
    }

    private companion object {
        const val TAG = "CronetCompare"
        const val MAX_SAMPLES = 200_000
        const val NANOS = 1_000_000_000L
        const val IDLE_WAIT_MS = 2_500L
        val STACKS = setOf("ours", "cronet", "okhttp", "okhttp-blocking")

        /** syscr and syscw from /proc/self/io: read and write family syscalls (not recvfrom/sendto, which skip the VFS). */
        fun ioSyscalls(): Pair<Long, Long> {
            val io =
                java.io
                    .File("/proc/self/io")
                    .readLines()
                    .associate { it.substringBefore(':') to it.substringAfter(':').trim() }
            return (io["syscr"]?.toLongOrNull() ?: -1) to (io["syscw"]?.toLongOrNull() ?: -1)
        }

        fun gcCount(): Long = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1

        fun readMemory(): Mem {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val rt = Runtime.getRuntime()
            return Mem(
                (rt.totalMemory() - rt.freeMemory()) / 1024,
                info.nativePss.toLong(),
                info.dalvikPss.toLong(),
                info.totalPss.toLong(),
            )
        }
    }
}
