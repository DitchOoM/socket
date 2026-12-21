package com.ditchoom.soak

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.testkit.Capture
import com.ditchoom.buffer.testkit.TrackingBufferFactory
import com.ditchoom.buffer.testkit.tracked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.transport.Accepted
import com.ditchoom.transport.Connected
import com.ditchoom.transport.EndSummary
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.File
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import javax.management.ObjectName
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Counters by name, safe from any thread. */
object Stats {
    private val counters = ConcurrentHashMap<String, LongAdder>()

    fun add(
        name: String,
        n: Long = 1,
    ) = counters.computeIfAbsent(name) { LongAdder() }.add(n)

    fun get(name: String): Long = counters[name]?.sum() ?: 0

    fun all(): Map<String, Long> = counters.mapValues { it.value.sum() }.toSortedMap()
}

/**
 * Every judgement that something went wrong, by kind, with the first few details of each kept and written out at once. A soak that
 * passes has none; a kind that is only information (an expected end) is a Stats counter, never a failure.
 */
object Failures {
    private val byKind = ConcurrentHashMap<String, MutableList<String>>()
    private val counts = ConcurrentHashMap<String, LongAdder>()
    private val printed = AtomicLong()

    fun record(
        kind: String,
        detail: String,
    ) {
        counts.computeIfAbsent(kind) { LongAdder() }.increment()
        val list = byKind.computeIfAbsent(kind) { java.util.Collections.synchronizedList(ArrayList()) }
        if (list.size < 25) list.add("${stamp()} $detail")
        if (printed.incrementAndGet() <= 400) println("FAIL ${stamp()} $kind: $detail")
    }

    fun total(): Long = counts.values.sumOf { it.sum() }

    fun summary(): Map<String, Long> = counts.mapValues { it.value.sum() }.toSortedMap()

    fun details(): Map<String, List<String>> = byKind.mapValues { it.value.toList() }.toSortedMap()
}

/** The ids of the links whose BYE arrived whole at the server, so the client can name any graceful end whose tail did not. */
object ByeLog {
    val ids: MutableSet<Long> = ConcurrentHashMap.newKeySet()
}

fun stamp(): String =
    java.time.LocalTime
        .now()
        .toString()
        .take(12)

/** Scenarios and operations that are running, and when they began: a watcher thread reports any that is older than its limit. */
object Watchdog {
    private class Entry(
        val name: String,
        val startNanos: Long,
        val limitNanos: Long,
    ) {
        @Volatile var reported = false
    }

    private val running = ConcurrentHashMap<Long, Entry>()
    private val ids = AtomicLong()
    private var dumped = false

    fun begin(
        name: String,
        limit: Duration,
    ): Long {
        val id = ids.incrementAndGet()
        running[id] = Entry(name, System.nanoTime(), limit.inWholeNanoseconds)
        return id
    }

    fun end(id: Long) {
        running.remove(id)
    }

    fun live(): Int = running.size

    fun start(dumpTo: File) {
        Thread {
            while (true) {
                Thread.sleep(2000)
                val now = System.nanoTime()
                for (e in running.values) {
                    if (!e.reported && now - e.startNanos > e.limitNanos) {
                        e.reported = true
                        Failures.record(
                            "HANG",
                            "${e.name} running ${(now - e.startNanos) / 1_000_000} ms, over its ${e.limitNanos / 1_000_000} ms",
                        )
                        if (!dumped) {
                            dumped = true
                            dumpTo.writeText(threadDump())
                        }
                    }
                }
            }
        }.also {
            it.isDaemon = true
            it.name = "soak-watchdog"
            it.start()
        }
    }
}

fun threadDump(): String =
    buildString {
        for (info in ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) append(info.toString())
    }

/** Runs one scenario under a limit, counting it and judging a hang, an exception that is not a cancellation. */
suspend fun scenario(
    name: String,
    limit: Duration = 60.seconds,
    body: suspend () -> Unit,
) {
    val id = Watchdog.begin(name, limit + 10.seconds)
    val t0 = System.nanoTime()
    try {
        withTimeout(limit) { body() }
        Stats.add("scn.$name.ok")
    } catch (e: TimeoutCancellationException) {
        Failures.record("HANG", "scenario $name did not finish within $limit")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Failures.record("EXC", "scenario $name threw ${e.stackTraceToString().lineSequence().take(8).joinToString(" | ")}")
    } finally {
        Watchdog.end(id)
        Stats.add("scn.$name.ms", (System.nanoTime() - t0) / 1_000_000)
    }
}

/** Times one operation that was given [deadline]; an answer later than the deadline and a slack is a failure, whatever the answer. */
inline fun <T> deadlined(
    what: String,
    deadline: Duration,
    slack: Duration = 3.seconds,
    block: () -> T,
): T {
    val t0 = System.nanoTime()
    val r = block()
    val took = (System.nanoTime() - t0) / 1_000_000
    if (took > (deadline + slack).inWholeMilliseconds) {
        Failures.record("DEADLINE", "$what took $took ms, its deadline was ${deadline.inWholeMilliseconds} ms")
    }
    return r
}

/** Paces a loop to at most [perSecond] starts a second, across every coroutine that waits on it. */
class RateLimiter(
    private val perSecond: Double,
) {
    private val mutex = Mutex()
    private var next = System.nanoTime()
    private val gap = (1e9 / perSecond).toLong()

    suspend fun acquire() {
        val wait =
            mutex.withLock {
                val now = System.nanoTime()
                val at = maxOf(now, next)
                next = at + gap
                at - now
            }
        if (wait > 0) delay(wait / 1_000_000 + 1)
    }
}

/** What the library's own facts said, by transport: how many links began and ended, how, and every warning it raised. */
class FactTap(
    val kind: String,
) : Observer {
    val begun = LongAdder()
    val ended = LongAdder()

    /**
     * The last Info-level facts of the TCP and TLS layers (how a link was closed, how it ended), bounded: the soak writes only warnings to
     * its facts file, and a stall wants what the library said about the links around it ([dumpRing]).
     */
    private val ring = java.util.ArrayDeque<String>()

    init {
        if (kind != "quic" && kind != "quicB") rings[kind] = this
    }

    /** Writes the ring to the facts file, headed by [why]: every connection's last events, so the stalled one can be matched by its ids. */
    fun dumpRing(why: String) {
        val lines = synchronized(ring) { ring.toList() }
        Watchtower.factLine("RING ${stamp()} $kind $why: ${lines.size} events")
        lines.forEach { Watchtower.factLine("RING $kind $it") }
    }

    private val warned =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** Events the observer's lane dropped because it was full: with any, begun and ended are not exact. */
    val dropped = LongAdder()

    override fun seen(event: Observed) {
        if (kind != "quic" && kind != "quicB" && event.level < Level.Warning) {
            synchronized(ring) {
                if (ring.size >= RING_SIZE) ring.removeFirst()
                ring.addLast("${stamp()} ${event.toString().take(300)}")
            }
        }
        when (event) {
            is Accepted, is Connected -> begun.increment()
            else -> if (event::class.simpleName == "QuicAccepted" || event::class.simpleName == "QuicConnected") begun.increment()
        }
        if (event is EndSummary) {
            ended.increment()
            Stats.add("$kind.end.${event.end::class.simpleName}")
        }
        if (event is com.ditchoom.sansio.Dropped) {
            dropped.add(event.count)
            Stats.add("$kind.fact.dropped", event.count)
        }
        if (event.level >= Level.Warning) {
            val name = event::class.simpleName ?: "?"
            Stats.add("$kind.fact.${event.level}.$name")
            // every warning, with its time, in the facts file; the log carries the first few of each kind (the buffer warnings are many)
            val line = "FACT ${stamp()} $kind ${event.level} $event"
            Watchtower.factLine(line)
            val count = Stats.get("$kind.fact.${event.level}.$name")
            if (count <= 3 ||
                (name != "BuffersEnded" && name != "BuffersGrowing" && name != "CloseNotSent" && warned.incrementAndGet() <= 400)
            ) {
                println(line.take(600))
            }
            if (event is com.ditchoom.quic.QuicTimerLate) Watchtower.trigger("$kind QuicTimerLate $event")
        }
    }

    fun live(): Long = begun.sum() - ended.sum()

    companion object {
        private const val RING_SIZE = 3000

        /** The TCP and TLS taps of this process, by kind, for the stall report. */
        val rings = java.util.concurrent.ConcurrentHashMap<String, FactTap>()
    }
}

/** The memory of one transport on one side, tracked: what is out when it is quiet is what leaked, or what the open links hold. */
class Memory(
    val kind: String,
) {
    val factory: TrackingBufferFactory =
        BufferFactory.Default.tracked(
            if (System.getProperty("soak.capture") ==
                "site"
            ) {
                Capture.Site
            } else {
                Capture.None
            },
        )
    val tap = FactTap(kind)

    /** `-Dsoak.tcpSendKiB=N`: every TCP and TLS socket asks the kernel for an N KiB send buffer (default: the system's). */
    private val tcpSendKiB: Int? = System.getProperty("soak.tcpSendKiB")?.toInt()

    fun config(base: TransportConfig = TransportConfig.Default): TransportConfig =
        base
            .withBufferFactory(factory)
            .withSlowStep((SlowStep.Over.of(50.milliseconds) as SlowStep.Over.Made.Ok).slowStep)
            .observe(AllLayers.Info, tap)

    /** The TCP options of every socket of the run: the send buffer of `-Dsoak.tcpSendKiB`, if set. */
    val tcpOptions: TcpOptions = tcpSendKiB?.let { TcpOptions.Default.withSendBuffer(it.KiB) } ?: TcpOptions.Default

    fun describe(): String {
        val out = factory.outstanding()
        val buffers = "outRuns=${out.runs.size} outHandles=${out.handleCount} misuse=${factory.misuse().size}"
        return "$buffers begun=${tap.begun.sum()} ended=${tap.ended.sum()}"
    }
}

object Resources {
    private val direct: BufferPoolMXBean? =
        ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).firstOrNull { it.name == "direct" }
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.UnixOperatingSystemMXBean
    private val diagnostics = ObjectName("com.sun.management:type=DiagnosticCommand")

    fun cpuSeconds(): Double = os.processCpuTime / 1e9

    fun threads(): Int = ManagementFactory.getThreadMXBean().threadCount

    fun threadGroups(): String =
        ManagementFactory
            .getThreadMXBean()
            .dumpAllThreads(false, false)
            .groupingBy { it.threadName.replace(Regex("[-#_ ]?\\d+.*$"), "") }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(10)
            .joinToString(",") { "${it.key}=${it.value}" }

    fun histogram(): String =
        ManagementFactory.getPlatformMBeanServer().invoke(
            diagnostics,
            "gcClassHistogram",
            arrayOf<Any>(arrayOf<String>()),
            arrayOf("[Ljava.lang.String;"),
        ) as String

    /** Instances of the library's own connection classes in a class histogram: what is alive, not what a fact said. */
    fun objects(histogram: String): String {
        val counts = linkedMapOf<String, Long>()
        for (line in histogram.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 4) continue
            val cls = parts[3].substringAfterLast('.')
            if (cls in
                setOf(
                    "CoreConnection",
                    "SeatTcpConnection",
                    "SeatAcceptedTcpConnection",
                    "TlsRecords",
                    "JvmTlsHandler",
                    "NioSeatChannel",
                    "CoreStream",
                )
            ) {
                counts[cls] = (counts[cls] ?: 0) + (parts[1].toLongOrNull() ?: 0)
            }
        }
        return counts.entries.joinToString(",") { "${it.key}=${it.value}" }
    }

    fun rssKb(): Long =
        runCatching {
            ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString())
                .redirectErrorStream(true)
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .trim()
                .toLong()
        }.getOrDefault(-1)

    /** The runs of the process's I/O pool that are out: live slabs' runs less the idle ones, summed over its classes. */
    fun poolRunsOut(): Long {
        return runCatching {
            val io = BufferPool.io

            fun field(name: String): Array<*> =
                io.javaClass
                    .getDeclaredField(name)
                    .also { it.isAccessible = true }
                    .get(io) as Array<*>

            fun out(
                pool: Any,
                runsPerSlab: Int,
            ): Long {
                fun call(prefix: String): Int {
                    val m = pool.javaClass.declaredMethods.first { it.name.startsWith(prefix) && it.parameterCount == 0 }
                    m.isAccessible = true
                    return m.invoke(pool) as Int
                }
                return call("liveSlabCount").toLong() * runsPerSlab - call("idleRunCount")
            }
            out(io, 16) + field("smalls").sumOf { out(it!!, 16) } + field("larges").sumOf { out(it!!, 8) }
        }.getOrDefault(-1)
    }

    /** Collects until the heap stops shrinking, then reads. */
    fun settled(): Map<String, Long> {
        var last = Long.MAX_VALUE
        repeat(8) {
            System.gc()
            Thread.sleep(150)
            val used = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            if (used >= last - 4096) return@repeat
            last = used
        }
        System.gc()
        Thread.sleep(250)
        val heap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        return linkedMapOf(
            "fds" to os.openFileDescriptorCount,
            "threads" to threads().toLong(),
            "heapMB" to heap / (1 shl 20),
            "directMB" to (direct?.memoryUsed ?: -1) / (1 shl 20),
            "directBufs" to (direct?.count ?: -1),
            "poolOut" to poolRunsOut(),
            "footprintMB" to (Watchtower.footprint(ProcessHandle.current().pid()).toLongOrNull() ?: -1),
        )
    }

    fun line(map: Map<String, Long>): String = map.entries.joinToString(" ") { "${it.key}=${it.value}" }
}
