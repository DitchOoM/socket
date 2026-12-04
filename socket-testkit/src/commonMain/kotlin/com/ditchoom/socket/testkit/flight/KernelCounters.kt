@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.testkit.flight

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** The kernel's system-wide UDP and IP counters at one moment: every process's traffic, not one test's. */
internal sealed interface KernelCounters {
    /** [values] by name ([NAMED_COUNTERS] spells the ones that mean a drop), read at [at]. */
    class Read(
        val at: TimeSource.Monotonic.ValueTimeMark,
        val values: Map<String, Long>,
    ) : KernelCounters

    /** This platform's counters could not be read, for [reason]. */
    class Unread(
        val reason: String,
    ) : KernelCounters
}

/** The counters now. Reads kernel files or runs `netstat`: never on a hot path. */
internal expect fun readKernelCounters(): KernelCounters

/** Runs [task] on a thread of its own where the platform has one, so the test's thread does not wait; else here. */
internal expect fun offTestThread(task: () -> Unit)

/** What else ran beside the test as the counters moved: this process, the other test workers, the load. */
internal expect fun concurrentContext(): String

/** The counters whose change means a datagram was dropped, written first and whatever they moved by. */
internal val NAMED_COUNTERS: List<String> =
    listOf(
        // macOS, `netstat -s -p udp` and `-p ip`.
        "udp: datagrams received / dropped due to full socket buffers",
        "udp: datagrams received / dropped due to no socket",
        "udp: datagrams received / with bad checksum",
        "udp: datagrams received / with incomplete header",
        "udp: datagrams received / with bad data length field",
        "ip: packets sent from this host / output packet dropped due to no bufs, etc.",
        // Linux, `/proc/net/snmp`, `/proc/net/snmp6` and `/proc/net/softnet_stat`.
        "Udp: RcvbufErrors",
        "Udp: SndbufErrors",
        "Udp: InErrors",
        "Udp: NoPorts",
        "Udp: InCsumErrors",
        "Udp6: RcvbufErrors",
        "Udp6: SndbufErrors",
        "Udp6: InErrors",
        "Udp6: NoPorts",
        "softnet: dropped",
        "softnet: time_squeeze",
    )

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

    /** A test begins: its counters are read off its thread; a read for an earlier test that lands late is dropped. */
    fun ask() {
        val asked = Baseline.Asked(TimeSource.Monotonic.markNow())
        state.store(asked)
        offTestThread { state.compareAndSet(asked, Baseline.Taken(asked.asked, readKernelCounters())) }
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
 * The counter file: the start and end reads, what else ran, every [NAMED_COUNTERS] entry either read has, then every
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
                    is KernelCounters.Unread -> "start: unread, ${first.reason}\n"
                    is KernelCounters.Read ->
                        when (end) {
                            is KernelCounters.Unread -> "end: unread, ${end.reason}\n"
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
        for (name in NAMED_COUNTERS) {
            val before = first.values[name]
            val after = last.values[name]
            if (before != null && after != null) append("  ").append(line(name, before, after)).append('\n')
        }
        append("every other counter that moved:\n")
        for ((name, after) in last.values) {
            val before = first.values[name] ?: continue
            if (after != before && name !in NAMED_COUNTERS) append("  ").append(line(name, before, after)).append('\n')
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

private val DIGITS = Regex("\\b\\d+\\b")
private val SPACE = Regex("\\s+")
private const val UDP6 = "Udp6"
