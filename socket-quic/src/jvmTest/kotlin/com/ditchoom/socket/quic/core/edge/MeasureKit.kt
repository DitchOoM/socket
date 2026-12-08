package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.NetShim
import com.ditchoom.socket.quic.core.loop.LoopSet
import jdk.jfr.Configuration
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordingFile
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.fail

/**
 * What the opt-in measurements share: their environment, a send and receive counting [NetShim], CPU and allocation by
 * thread group, a report, and a JFR profile summarised by thread group. A measurement is never a gate.
 */
internal object MeasureKit {
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

    fun int(
        name: String,
        default: Int,
    ): Int = env(name)?.let { it.toIntOrNull() ?: fail("$name is a whole number, not $it") } ?: default

    fun ints(
        name: String,
        default: List<Int>,
    ): List<Int> =
        env(name)?.split(',')?.map { it.trim().toIntOrNull() ?: fail("$name is a comma list of whole numbers, not $it") } ?: default

    /** The median and the range of [of]: `median [min-max]`. */
    fun spread(of: List<Double>): String {
        if (of.isEmpty()) return "-"
        val sorted = of.sorted()
        return "%.2f [%.2f-%.2f]".format(sorted[sorted.size / 2], sorted.first(), sorted.last())
    }

    fun platform(): String =
        "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "${Runtime.getRuntime().availableProcessors()} cpus, JDK ${Runtime.version()}"
}

/** The kernel calls of one end, counted: send calls and the datagrams they took, receive calls and what they returned. */
internal class CountingShim(
    private val real: NetShim,
) : NetShim by real {
    val sendCalls = AtomicLong()
    val sent = AtomicLong()
    val receiveCalls = AtomicLong()
    val received = AtomicLong()

    override fun udpSend(
        fd: Int,
        family: Int,
        mode: Int,
        base: Long,
        stride: Int,
        records: Long,
        count: Int,
        segments: Int,
    ): Long {
        val result = real.udpSend(fd, family, mode, base, stride, records, count, segments)
        sendCalls.incrementAndGet()
        sent.addAndGet(result and 0xFFFF_FFFFL)
        return result
    }

    override fun udpRecv(
        fd: Int,
        mode: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = counted(real.udpRecv(fd, mode, records, count, size))

    override fun udpRecvCoalesced(
        fd: Int,
        records: Long,
        count: Int,
        size: Int,
    ): Long = counted(real.udpRecvCoalesced(fd, records, count, size))

    private fun counted(result: Long): Long {
        receiveCalls.incrementAndGet()
        received.addAndGet(result and 0xFFFF_FFFFL)
        return result
    }

    fun snapshot() = Calls(sendCalls.get(), sent.get(), receiveCalls.get(), received.get())

    /** Kernel calls and their datagrams at one moment; their difference is a cell's. */
    data class Calls(
        val sendCalls: Long,
        val sent: Long,
        val receiveCalls: Long,
        val received: Long,
    ) {
        operator fun minus(other: Calls) =
            Calls(sendCalls - other.sendCalls, sent - other.sent, receiveCalls - other.receiveCalls, received - other.received)
    }
}

/** The live threads of one group, by [name]: their CPU and the bytes they allocated, summed. */
internal class ThreadGroupMeter(
    val name: ThreadGroupName,
) {
    private fun ids(): LongArray =
        Thread
            .getAllStackTraces()
            .keys
            .filter { name.holds(it.name) }
            .map { it.threadId() }
            .toLongArray()

    fun cpuNanos(): Long = ids().sumOf { MeasureKit.threads.getThreadCpuTime(it).coerceAtLeast(0) }

    fun allocatedBytes(): Long = MeasureKit.threads.getThreadAllocatedBytes(ids()).sumOf { it.coerceAtLeast(0) }

    /** The group's CPU and bytes allocated together. */
    fun use(): Spent {
        val ids = ids()
        return Spent(
            ids.sumOf { MeasureKit.threads.getThreadCpuTime(it).coerceAtLeast(0) },
            MeasureKit.threads.getThreadAllocatedBytes(ids).sumOf { it.coerceAtLeast(0) },
        )
    }
}

/** A thread group, by the names of its threads. */
internal enum class ThreadGroupName {
    ServerLoop {
        override fun holds(thread: String) = thread.startsWith(SERVER_THREAD) && !thread.startsWith(SERVER_HANDLER_THREAD)
    },
    ServerHandlers {
        override fun holds(thread: String) = thread.startsWith(SERVER_HANDLER_THREAD)
    },
    ClientLoops {
        override fun holds(thread: String) = thread.startsWith(LoopSet.THREAD_PREFIX) && !thread.startsWith(LoopSet.HANDLER_THREAD_PREFIX)
    },
    ;

    abstract fun holds(thread: String): Boolean
}

/** CPU time and bytes allocated by a process or a thread group, at one moment; their difference is a cell's. */
internal data class Spent(
    val cpuNanos: Long,
    val allocatedBytes: Long,
) {
    operator fun minus(other: Spent) = Spent(cpuNanos - other.cpuNanos, allocatedBytes - other.allocatedBytes)

    companion object {
        fun now() = Spent(MeasureKit.os.processCpuTime, MeasureKit.threads.totalThreadAllocatedBytes)
    }
}

/** Lines printed and kept, written to `build/measure/<name>.txt` at the end. */
internal class MeasureReport(
    private val name: String,
) {
    private val text = StringBuilder()

    fun say(line: String) {
        println(line)
        text.appendLine(line)
    }

    fun write(): File {
        val file = File("build/measure/$name.txt")
        file.parentFile.mkdirs()
        file.writeText(text.toString())
        say("[measure] report: ${file.absolutePath}")
        return file
    }
}

/**
 * A JFR profile around [body] when `MEASURE_PROFILE=1`: method samples (Java and native, every millisecond) and
 * allocation samples, dumped to `build/measure/<name>.jfr`, then the top frames of each thread group in [groups] said.
 */
internal inline fun profiled(
    name: String,
    report: MeasureReport,
    groups: List<ThreadGroupName>,
    body: () -> Unit,
) {
    if (MeasureKit.env("MEASURE_PROFILE") != "1") return
    val file = File("build/measure/${name.replace(Regex("[^A-Za-z0-9]+"), "-")}.jfr")
    file.parentFile.mkdirs()
    Recording(Configuration.getConfiguration("profile")).use { recording ->
        recording.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1))
        recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1))
        recording.enable("jdk.ObjectAllocationSample").with("throttle", "1000/s")
        WAITS.forEach { recording.enable(it).withThreshold(java.time.Duration.ofMillis(1)).withStackTrace() }
        recording.start()
        body()
        recording.stop()
        recording.dump(file.toPath())
    }
    report.say("[measure] profile of $name: ${file.absolutePath}")
    JfrTops.say(file, groups, report)
}

/** The kinds of event that record a thread waiting. */
internal val WAITS = listOf("jdk.ThreadPark", "jdk.ThreadSleep", "jdk.JavaMonitorWait", "jdk.JavaMonitorEnter")

/** The top frames of a recording, by thread group: where samples landed, and what allocated the most bytes. */
internal object JfrTops {
    private const val TOP = 8
    private const val IDLE = "pollerWait"

    fun say(
        file: File,
        groups: List<ThreadGroupName>,
        report: MeasureReport,
    ) {
        val events = RecordingFile.readAllEvents(file.toPath())
        // Wall time no CPU profile sees: where any thread parked, slept or waited a millisecond or more.
        val waits = events.filter { it.eventType.name in WAITS }
        report.say("[measure]   waits of 1 ms or more, any thread: ${waits.size}, by first library frame (total ms, count):")
        waits
            .groupBy { "${it.thread?.javaName?.substringBefore('-')} ${firstOurs(it)}" }
            .mapValues { (_, of) -> of.sumOf { it.duration.toNanos() } / 1e6 to of.size }
            .entries
            .sortedByDescending { it.value.first }
            .take(TOP)
            .forEach { (site, total) -> report.say("[measure]     %9.1f ms %6d %s".format(total.first, total.second, site)) }
        for (group in groups) {
            val mine = events.filter { event -> threadOf(event)?.let(group::holds) == true }
            val sampled = mine.filter { it.eventType.name == "jdk.ExecutionSample" || it.eventType.name == "jdk.NativeMethodSample" }
            // A loop parked in its poller is idle, not working: those samples are counted apart.
            val samples = sampled.filterNot { firstOurs(it).endsWith(".$IDLE") }
            val leaves = samples.groupingBy { leaf(it) }.eachCount()
            val total = samples.size.coerceAtLeast(1)
            report.say(
                "[measure]   $group: ${samples.size} busy method samples (${sampled.size - samples.size} idle in $IDLE); top leaf frames:",
            )
            leaves.entries.sortedByDescending { it.value }.take(TOP).forEach { (frame, count) ->
                report.say("[measure]     %5.1f%% %s".format(100.0 * count / total, frame))
            }
            val ours = samples.groupingBy { firstOurs(it) }.eachCount()
            report.say("[measure]   $group: top first library frames (inclusive of what they call):")
            ours.entries.sortedByDescending { it.value }.take(TOP).forEach { (frame, count) ->
                report.say("[measure]     %5.1f%% %s".format(100.0 * count / total, frame))
            }
            val allocations = mine.filter { it.eventType.name == "jdk.ObjectAllocationSample" }
            val weight = allocations.sumOf { it.getLong("weight") }.coerceAtLeast(1)
            report.say("[measure]   $group: ${allocations.size} allocation samples, top sites by weight (class @ first library frame):")
            allocations
                .groupBy { "${it.getClass("objectClass")?.name} @ ${firstOurs(it)}" }
                .mapValues { (_, of) -> of.sumOf { it.getLong("weight") } }
                .entries
                .sortedByDescending { it.value }
                .take(TOP)
                .forEach { (site, bytes) -> report.say("[measure]     %5.1f%% %s".format(100.0 * bytes / weight, site)) }
        }
    }

    /** A method sample names the thread it sampled, not the one that recorded it. */
    private fun threadOf(event: RecordedEvent): String? =
        when (event.hasField("sampledThread")) {
            true -> event.getThread("sampledThread")?.javaName
            false -> event.thread?.javaName
        }

    /** The method a sample landed in, past the generated FFM downcall stubs and method handle forms. */
    private fun leaf(event: RecordedEvent): String =
        event.stackTrace
            ?.frames
            ?.firstOrNull { frame ->
                frame.method.type.name
                    .let { !it.contains(".0x") && !it.startsWith("java.lang.invoke") }
            }?.method
            ?.let { "${it.type.name.substringAfterLast('.')}.${it.name}" } ?: "(no stack)"

    private fun firstOurs(event: RecordedEvent): String =
        event.stackTrace
            ?.frames
            ?.firstOrNull {
                it.method.type.name
                    .startsWith("com.ditchoom")
            }?.method
            ?.let { "${it.type.name.substringAfterLast('.')}.${it.name}" } ?: "(no library frame)"
}
