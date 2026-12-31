@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network.recorded

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import java.io.File

/** One connection's trace files in a folder of recordings, and where its device's own log is. */
internal sealed interface Recorded {
    val files: List<File>

    /** The walk app on Android: the trace in parts, the device's log in the event files beside it. */
    class Android(
        val name: String,
        override val files: List<File>,
        val events: Lazy<AndroidEvents>,
    ) : Recorded

    /** The probe on an iPhone: the device's lines are in the trace. */
    class Apple(
        override val files: List<File>,
        val build: String,
    ) : Recorded
}

/** What came of one trace. */
internal sealed interface Read {
    class Connection(
        val it: RecordedConnection,
    ) : Read

    class Refused(
        val why: String,
    ) : Read
}

/** The recordings under [root], each connection once however many copies of a phone's folder hold it. */
internal class Recordings(
    root: File,
) {
    val all: List<Recorded>

    init {
        val android = HashMap<String, Recorded.Android>()
        val apple = HashMap<String, Recorded.Apple>()
        for (folder in root.walkTopDown().filter { it.isDirectory }) {
            val files =
                folder
                    .listFiles()
                    .orEmpty()
                    .filter { it.isFile }
                    .sortedBy { it.name }
            val events = files.filter { EVENTS.matches(it.name) }
            val log = lazy { AndroidEvents(events) }
            for ((name, parts) in files.filter { PART.matches(it.name) }.groupBy { PART.matchEntire(it.name)!!.groupValues[1] }) {
                if (events.isEmpty()) continue
                val was = android[name]
                // Of two copies the later one: it has all that the earlier one has.
                if (was == null ||
                    was.files.sumOf { it.length() } < parts.sumOf { it.length() }
                ) {
                    android[name] = Recorded.Android(name, parts, log)
                }
            }
            val traces = files.filter { CONNECTION.matches(it.name) }
            if (traces.isEmpty()) continue
            val builds = buildsOf(File(folder.parentFile, "quic-handoff-probe.log"))
            var build = builds[FIRST] ?: "?"
            for (trace in traces) {
                build = builds[trace.nameWithoutExtension] ?: build
                // The probe counts its connections from 1 in every run: the first line's clock tells two runs apart.
                val key = trace.name + firstClockOf(trace)
                val was = apple[key]
                if (was == null || was.files.single().length() < trace.length()) apple[key] = Recorded.Apple(listOf(trace), build)
            }
        }
        all = android.toSortedMap().values + apple.toSortedMap().values
    }

    private fun firstClockOf(trace: File): String =
        trace
            .bufferedReader()
            .use {
                it.readLine().orEmpty()
            }.split(' ', limit = 3)
            .getOrElse(1) { "" }

    private fun buildsOf(log: File): Map<String, String> {
        if (!log.exists()) return emptyMap()
        val builds = HashMap<String, String>()
        var build = "?"
        log.eachLine { line ->
            if (" build=" in line) {
                build = line.substringAfter(" build=").substringBefore(' ').take(BUILD)
                builds.putIfAbsent(FIRST, build)
            }
            if (" conn=conn-" in line) builds[line.substringAfter(" conn=").substringBefore(' ')] = build
        }
        return builds
    }

    companion object {
        private val EVENTS = Regex("""events-\d+(\.kept)?\.gz""")
        private val PART = Regex("""trace-((?:quic|old)-v[46]-\w+-\d+|h3-\w+-\d+)-\d+(\.kept)?\.gz""")
        private val CONNECTION = Regex("""conn-v[46]-\d+\.trace""")
        private const val BUILD = 12

        /** The key of the build a log begins with. */
        private const val FIRST = ""

        /** How much later than the call the trace may begin, in milliseconds: the first of an app's start loads its libraries in between. */
        private const val ANDROID_LATEST = 450.0
        private const val APPLE_LATEST = 80.0

        /** Reads [recorded] with and without the late answers that are worked out; both from one pass over its files. */
        fun read(recorded: Recorded): Map<LateAnswers, Read> {
            val trace = TraceLines(recorded.files)
            if (trace.established <
                0
            ) {
                return LateAnswers.entries.associateWith { Read.Refused("never connected, or its start is not there") }
            }
            return when (recorded) {
                is Recorded.Android -> {
                    val events = recorded.events.value
                    val begun =
                        events.dials[recorded.name]
                            ?: return LateAnswers.entries.associateWith { Read.Refused("no line of its dial in the device's log") }
                    val lane = recorded.name.substringBefore('-')
                    read("${events.model} $lane", events.builds.getValue(recorded.name), trace, events.log, begun, ANDROID_LATEST)
                }
                is Recorded.Apple -> {
                    val begun =
                        trace.osNet.firstOrNull()
                            ?: return LateAnswers.entries.associateWith { Read.Refused("no line of the device in the trace") }
                    val ids = HashMap<NetworkKind, NetworkId>()
                    val moments = trace.osNet.map { (at, fields) -> AppleLines.moment(at / 1e6, fields, ids) }
                    read("iPhone quic", recorded.build, trace, DeviceLog(moments), begun.first / 1e6, APPLE_LATEST)
                }
            }
        }

        private fun read(
            device: String,
            build: String,
            trace: TraceLines,
            log: DeviceLog,
            begun: Double,
            latest: Double,
        ): Map<LateAnswers, Read> =
            LateAnswers.entries.associateWith { late ->
                val of = FactsOf(trace, log, begun, latest, late)
                if (log.indexAt(begun + trace.established / 1e6) < 0) {
                    Read.Refused("the device's log begins after the connection")
                } else {
                    val facts = of.read()
                    val moved = trace.marks.filter { it.name == "Moved" && it.at >= trace.established }.map { Nanos(it.at) }
                    Read.Connection(
                        RecordedConnection(device, build, facts, Nanos(maxOf(trace.last, facts.last().at.raw)), moved, of.tally),
                    )
                }
            }
    }
}
