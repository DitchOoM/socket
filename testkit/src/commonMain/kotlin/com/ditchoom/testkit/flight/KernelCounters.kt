@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** The kernel's system-wide UDP and IP counters at one moment: every process's traffic, not one test's. */
internal sealed interface KernelCounters {
    /** [values] by name ([DropCounter] lists the ones that mean a drop), read at [at]. */
    class Read(
        val at: TimeSource.Monotonic.ValueTimeMark,
        val values: Map<String, Long>,
    ) : KernelCounters

    /** This platform's counters could not be read, for [why]. */
    class Unread(
        val why: Unreadable,
    ) : KernelCounters
}

/** Why the kernel's counters were not read. */
internal sealed interface Unreadable {
    /** This runtime does not read them: Kotlin/Native, JS, Wasm. */
    class NotOnThisRuntime(
        val runtime: String,
    ) : Unreadable {
        override fun toString() = "$runtime test runs do not read the kernel's counters"
    }

    /** None of the sources this reader knows is on this host: [looked] names each one looked for. */
    class NoSource(
        val looked: List<String>,
    ) : Unreadable {
        override fun toString() = "none of ${looked.joinToString()} is here"
    }

    /** A counter file [path] was there and its read threw [failed]. */
    class FileFailed(
        val path: String,
        val failed: Exception,
    ) : Unreadable {
        override fun toString() = "reading $path threw $failed"
    }

    /** The counter tool ran as [command] and did not print its counters. */
    sealed interface ToolFailed : Unreadable {
        val command: String

        class RanPast(
            override val command: String,
            val boundSeconds: Long,
        ) : ToolFailed {
            override fun toString() = "$command ran past ${boundSeconds}s"
        }

        class Exited(
            override val command: String,
            val code: Int,
            val printed: String,
        ) : ToolFailed {
            override fun toString() = "$command exited $code: $printed"
        }

        class Threw(
            override val command: String,
            val failed: Exception,
        ) : ToolFailed {
            override fun toString() = "$command threw $failed"
        }

        /** The one shell that runs every read ended, so no later read is made. */
        class ShellEnded(
            override val command: String,
        ) : ToolFailed {
            override fun toString() = "the shell running $command ended"
        }
    }
}

/** The counters now. Reads kernel files or runs `netstat`: never on a hot path. */
internal expect fun readKernelCounters(): KernelCounters

/**
 * Runs [task] on the counters' own thread where the platform has one, so the test's thread does not wait; else here.
 * The first call starts, on the calling thread, whatever process the reads need.
 */
internal expect fun offTestThread(task: () -> Unit)

/**
 * Who holds each of the UDP [ports] now, by every address, from the operating system's own table: a datagram to a port goes to
 * the most specific socket bound to it, so a second owner of a port the test thinks is its own explains a silence.
 */
internal expect fun udpPortOwners(ports: Set<Int>): String

/** What else ran beside the test as the counters moved: this process, the other test workers, the load. */
internal expect fun concurrentContext(): String

/**
 * The kernel counters whose change means a datagram was dropped or refused, in the order the counter file writes them,
 * each with the name every platform family gives it. Newer macOS prints the singular `datagram received`, older the
 * plural, so a macOS name is spelled both ways. A counter not listed here is only ever written as one that moved.
 */
internal enum class DropCounter(
    val names: List<String>,
) {
    /** The receive buffer was full: the drop a too-small `SO_RCVBUF` causes, the one these tests chase. */
    FullSocketBuffer(macUdp("dropped due to full socket buffers") + linuxUdp("RcvbufErrors")),

    /** Receive errors the platform does not split by cause. Windows does not count a buffer-full drop here or anywhere. */
    ReceiveErrors(windowsUdp("Receive Errors") + linuxUdp("InErrors")),

    /** No socket listened on the port: the datagram went nowhere, which a test that sends early or late reads as loss. */
    NoSocket(macUdp("dropped due to no socket") + windowsUdp("No Ports") + linuxUdp("NoPorts")),

    /** The checksum failed, so the datagram was corrupt, not lost to a full queue. */
    BadChecksum(macUdp("with bad checksum") + linuxUdp("InCsumErrors")),

    /** The datagram was shorter than a UDP header: malformed, discarded. */
    IncompleteHeader(macUdp("with incomplete header")),

    /** The UDP length field disagreed with the datagram's size: malformed, discarded. */
    BadLength(macUdp("with bad data length field")),

    /** A unicast datagram matched no connection in the kernel's hash: discarded the way no socket is. */
    NotForHashedPcb(macUdp("not for hashed pcb")),

    /** The send side ran out of buffers (macOS IP output) or the socket's send buffer was full (Linux). */
    SendNoBuffers(
        listOf("ip: packet sent from this host / output packet dropped due to no bufs, etc.") +
            listOf("ip: packets sent from this host / output packet dropped due to no bufs, etc.") +
            linuxUdp("SndbufErrors"),
    ),

    /** The Linux per-CPU input backlog was full: a drop before UDP sees the datagram. */
    SoftnetBacklog(listOf("softnet: dropped")),

    /** The Linux softirq ran out of budget with packets waiting: delay that precedes a backlog drop, not a drop itself. */
    SoftnetSqueeze(listOf("softnet: time_squeeze")),
    ;

    companion object {
        private val BY_NAME: Map<String, DropCounter> = entries.flatMap { kind -> kind.names.map { it to kind } }.toMap()

        /** The kind of the counter written as [name], or null when it is not one that means a drop. */
        fun of(name: String): DropCounter? = BY_NAME[name]
    }
}

/** `netstat -s -p udp` on macOS nests these under `datagram received`; macOS 27 prints it singular, older plural. */
private fun macUdp(what: String): List<String> = listOf("datagram", "datagrams").map { "udp: $it received / $what" }

private fun windowsUdp(what: String): List<String> = listOf("UDP IPv4", "UDP IPv6").map { "$it: $what" }

private fun linuxUdp(what: String): List<String> = listOf("Udp", "Udp6").map { "$it: $what" }

/** The counters read when the running test began, read off its thread. */
internal sealed interface Baseline {
    data object None : Baseline

    /** Asked for at [asked]; not read yet. */
    class Asked(
        val asked: TimeSource.Monotonic.ValueTimeMark,
    ) : Baseline

    class Taken(
        val asked: TimeSource.Monotonic.ValueTimeMark,
        val counters: KernelCounters,
    ) : Baseline
}

/**
 * The kernel counters at each recorded test's start, so that its failure writes what moved while it ran. The read is
 * asked for when the test begins and made on another thread: the test's own thread pays one store.
 */
internal object KernelBaseline {
    private val state = AtomicReference<Baseline>(Baseline.None)

    /**
     * A test begins: its counters are read off its thread. A read still queued when a later test asks is never made, so
     * a run of short tests costs one read at a time, not one each.
     */
    fun ask() {
        val asked = Baseline.Asked(TimeSource.Monotonic.markNow())
        state.store(asked)
        offTestThread {
            if (state.load() === asked) state.compareAndSet(asked, Baseline.Taken(asked.asked, readKernelCounters()))
        }
    }

    fun current(): Baseline = state.load()

    /** Waits up to [bound] for this test's read; for a test that needs the baseline before it makes traffic. */
    fun awaitTaken(bound: Duration): Baseline {
        val until = TimeSource.Monotonic.markNow() + bound
        while (true) {
            val now = state.load()
            if (now !is Baseline.Asked || until.hasPassedNow()) return now
            pauseWatchThread(POLL)
        }
    }

    private val POLL = 5.milliseconds
}

/**
 * The counter file at a failure. The end is read before the start is looked at: both reads run one after another on the
 * counters' thread, so the start's read, asked for when the test began, is done once the end's returns. Looking first
 * saw a start still being read whenever the test failed sooner than one read takes (two `netstat` runs on Windows,
 * about 150 ms), and the file then held no counters at all.
 */
internal fun kernelCountersFileNow(
    context: String,
    read: () -> KernelCounters = ::readKernelCounters,
): String {
    val end = read()
    return kernelCountersFile(KernelBaseline.current(), end, context)
}

/**
 * The counter file: the start and end reads, what else ran, every [DropCounter] either read has, then every
 * other counter that moved.
 */
internal fun kernelCountersFile(
    baseline: Baseline,
    end: KernelCounters,
    context: String,
): String =
    "kernel UDP/IP counters, system-wide: a delta counts every process's datagrams, not this test's alone\n$context\n" +
        when (baseline) {
            is Baseline.None -> "start: never asked for (no recorded body began)\n"
            is Baseline.Asked -> "start: asked for ${baseline.asked.elapsedNow()} ago and not read by the failure\n"
            is Baseline.Taken ->
                when (val first = baseline.counters) {
                    is KernelCounters.Unread -> "start: unread, ${first.why}\n"
                    is KernelCounters.Read ->
                        when (end) {
                            is KernelCounters.Unread -> "end: unread, ${end.why}\n"
                            is KernelCounters.Read -> deltas(baseline.asked, first, end)
                        }
                }
        }

private fun deltas(
    began: TimeSource.Monotonic.ValueTimeMark,
    first: KernelCounters.Read,
    last: KernelCounters.Read,
): String =
    buildString {
        append("start read ").append(first.at - began).append(" after the test began; end read ")
        append(last.at - began).append(" after it began, at the failure\n")
        append("drop counters:\n")
        for (kind in DropCounter.entries) {
            for (name in kind.names) {
                val before = first.values[name]
                val after = last.values[name]
                if (before != null && after != null) append("  ").append(line(name, before, after)).append('\n')
            }
        }
        val fullBuffer = DropCounter.FullSocketBuffer.names
        // Windows' UDP statistics hold no count of a datagram dropped for a full socket buffer: say that, not "+0".
        if (fullBuffer.none { it in first.values && it in last.values }) {
            append("  full socket buffer drops: not available on this host (no kernel counter for it)\n")
        }
        append("every other counter that moved:\n")
        for ((name, after) in last.values) {
            val before = first.values[name] ?: continue
            if (after != before && DropCounter.of(name) == null) append("  ").append(line(name, before, after)).append('\n')
        }
    }

private fun line(
    name: String,
    before: Long,
    after: Long,
): String {
    val delta = after - before
    return "$name: ${if (delta >= 0) "+" else ""}$delta ($before -> $after)"
}

/**
 * macOS `netstat -s -p <protocol>` output as counters: a line `<count> <what>` under the protocol's `<protocol>:` header is
 * `<protocol>: <what>`, one nested under another is `<protocol>: <outer> / <what>`; numbers inside `<what>` read as `#`.
 */
internal fun netstatCounters(text: String): Map<String, Long> {
    val counters = LinkedHashMap<String, Long>()
    var section = ""
    val parents = ArrayList<String>()
    for (raw in text.lines()) {
        if (raw.isBlank()) continue
        val depth = raw.takeWhile { it == '\t' }.length
        val body = raw.trim()
        if (depth == 0) {
            section = body.removeSuffix(":")
            parents.clear()
            continue
        }
        val count = body.substringBefore(' ').toLongOrNull()
        val what = (if (count == null) body else body.substringAfter(' ')).replace(DIGITS, "#").removeSuffix(":")
        while (parents.size >= depth) parents.removeAt(parents.size - 1)
        val name = "$section: " + (parents + what).joinToString(" / ")
        parents += what
        if (count != null && name !in counters) counters[name] = count
    }
    return counters
}

/**
 * Windows `netstat -s -p UDP` (or `UDPv6`) output as counters: under a header `UDP Statistics for IPv4`, a line
 * `Receive Errors = 3` is `UDP IPv4: Receive Errors`.
 */
internal fun windowsNetstatCounters(text: String): Map<String, Long> {
    val counters = LinkedHashMap<String, Long>()
    var section = ""
    for (raw in text.lines()) {
        val line = raw.trim()
        WINDOWS_HEADER.matchEntire(line)?.let { section = "${it.groupValues[1]} ${it.groupValues[2]}" }
        val (name, value) = line.split('=').takeIf { it.size == 2 } ?: continue
        val count = value.trim().toLongOrNull() ?: continue
        if (section.isNotEmpty()) counters["$section: ${name.trim()}"] = count
    }
    return counters
}

/** Linux `/proc/net/snmp`: a header line `Proto: Name …` and a value line `Proto: 1 …` per protocol; read as `Proto: Name`. */
internal fun snmpCounters(text: String): Map<String, Long> {
    val counters = LinkedHashMap<String, Long>()
    val lines = text.lines().filter { it.isNotBlank() }
    var i = 0
    while (i + 1 < lines.size) {
        val names = lines[i].trim().split(SPACE)
        val values = lines[i + 1].trim().split(SPACE)
        if (names.first() == values.first() && names.size == values.size) {
            val proto = names.first().removeSuffix(":")
            for (k in 1 until names.size) values[k].toLongOrNull()?.let { counters["$proto: ${names[k]}"] = it }
            i += 2
        } else {
            i += 1
        }
    }
    return counters
}

/** Linux `/proc/net/snmp6`: `Udp6InErrors 0` per line; the `Udp6` ones read as `Udp6: InErrors`. */
internal fun snmp6Counters(text: String): Map<String, Long> {
    val counters = LinkedHashMap<String, Long>()
    for (line in text.lines()) {
        val parts = line.trim().split(SPACE)
        if (parts.size != 2 || !parts[0].startsWith(UDP6)) continue
        parts[1].toLongOrNull()?.let { counters["$UDP6: ${parts[0].removePrefix(UDP6)}"] = it }
    }
    return counters
}

/** Linux `/proc/net/softnet_stat`: a hex row per CPU, its second column the backlog drops, its third the squeezes; summed. */
internal fun softnetCounters(text: String): Map<String, Long> {
    var dropped = 0L
    var squeezed = 0L
    for (line in text.lines()) {
        val columns = line.trim().split(SPACE)
        if (columns.size < 3) continue
        dropped += columns[1].toLongOrNull(16) ?: 0L
        squeezed += columns[2].toLongOrNull(16) ?: 0L
    }
    return linkedMapOf("softnet: dropped" to dropped, "softnet: time_squeeze" to squeezed)
}

private val WINDOWS_HEADER = Regex("(\\S+) Statistics for (\\S+)")
private val DIGITS = Regex("\\b\\d+\\b")
private val SPACE = Regex("\\s+")
private const val UDP6 = "Udp6"
