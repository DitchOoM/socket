@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.trace.BuffersRead
import com.ditchoom.trace.EndedFlight
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.FlightSpill
import com.ditchoom.trace.FlightsDropped
import com.ditchoom.trace.HandOffReport
import com.ditchoom.trace.KeepStart
import com.ditchoom.trace.KeptRecord
import com.ditchoom.trace.LiveFlight
import com.ditchoom.trace.LiveFlights
import com.ditchoom.trace.LiveRead
import com.ditchoom.trace.LoopAnswer
import com.ditchoom.trace.LoopRead
import com.ditchoom.trace.LoopStop
import com.ditchoom.trace.LoopTally
import com.ditchoom.trace.OpenedSocket
import com.ditchoom.trace.ParkedFlights
import com.ditchoom.trace.Recording
import com.ditchoom.trace.SocketDropsRead
import com.ditchoom.trace.SpilledFlight
import com.ditchoom.trace.StartedLoop
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The test a failure's recordings are filed under: a directory per [testClass], a file prefix per [method]. */
class TestName(
    val testClass: String,
    val method: String,
)

/** One trace file to write: named by [label], holding [events], described in a failure by [holds]. */
class TraceFile(
    val label: String,
    val holds: String,
    val events: List<TraceEvent>,
)

/** What a failed test's flight evidence came to. */
sealed interface EvidenceWritten {
    /** The line a failure carries: the files written, or why there are none. */
    val note: String

    /** The files written, each with what it holds; the note names every stopped loop's end before the files. */
    @Value
    class Files internal constructor(
        internal val files: List<WrittenFile>,
    ) : EvidenceWritten {
        /** Where each file was written. */
        val paths: List<FilePath> get() = files.map { filePathOf(it.path) }

        override val note: String
            get() {
                val loops = files.filterIsInstance<WrittenFile.Loop>().map { it.holds }
                val running = files.filterIsInstance<WrittenFile.LiveLoop>().map { it.holds }
                val ends = files.filterIsInstance<WrittenFile.Trace>().map { "${it.label}: ${it.holds}" }
                val packets = files.count { it is WrittenFile.Packets }
                val named = files.take(NAMED_FILES).joinToString("\n  ") { "${it.path} (${it.holds})" }
                val more = files.size - NAMED_FILES
                return (if (loops.isEmpty()) "" else "loops stopped: ${loops.joinToString()}\n") +
                    (if (running.isEmpty()) "" else "loops not stopped at the failure: ${running.joinToString()}\n") +
                    (if (ends.isEmpty()) "" else "connections ended (${ends.size}):\n  ${ends.joinToString("\n  ")}\n") +
                    (if (packets == 0) "" else "heavy capture: on (an earlier red here named no cause), $packets packet dump(s)\n") +
                    "flight recordings (${files.size} files):\n  $named" + if (more > 0) "\n  and $more more beside them" else ""
            }
    }

    /** No connection ended and no loop stopped while the test ran. */
    data object NoConnections : EvidenceWritten {
        override val note: String get() = "flight recordings: no connection ended during the test"
    }

    /** [directory] could not be written. */
    @Value
    class Unwritable internal constructor(
        val directory: FilePath,
    ) : EvidenceWritten {
        override val note: String get() = "flight recordings: could not write under $directory"
    }
}

/** One file a failed test's evidence wrote, at [path]. */
internal sealed interface WrittenFile {
    val path: String

    /** What the file holds, as a failure message names it. */
    val holds: String

    /** A connection's flight recording, [label] its name in the bundle; [holds] names how the connection ended, in full. */
    class Trace(
        override val path: String,
        val label: String,
        override val holds: String,
    ) : WrittenFile

    /** Why the event loop [loop] stopped, with the stack of what it threw. */
    class Loop(
        override val path: String,
        val loop: String,
        val stop: LoopStop,
    ) : WrittenFile {
        override val holds: String get() = "$loop ${phraseOf(stop)}"
    }

    /** A loop that had not stopped when the test failed: what its own thread answered, [holds] says how. */
    class LiveLoop(
        override val path: String,
        override val holds: String,
    ) : WrittenFile

    /** Each UDP socket the test opened: its granted buffers and what the kernel dropped for it alone. */
    class Sockets(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "socket buffers and drops"
    }

    /** The kernel's system-wide UDP and IP counters' deltas over the test, with what else ran beside it. */
    class Kernel(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "kernel UDP counter deltas"
    }

    /** The coroutines alive when the test failed. */
    class Coroutines(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "coroutine dump"
    }

    /** The job tree under the test body's root when the test failed. */
    class Jobs(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "job tree"
    }

    /** Each coroutine's resumes and suspensions under the test body, and its last one. */
    class Resumes(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "resume trail"
    }

    /** Every thread's stack when the test stalled. */
    class Threads(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "thread stacks"
    }

    /** Every datagram's write → hand-off gap across the loops' and connections' recordings, slowest first. */
    class HandOffs(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "write → hand-off gaps"
    }

    /** What the layers told while the test ran (TCP, UDP, scopes, network), the latest facts of a ring, oldest first. */
    class Layers(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "layer facts of the failure ring"
    }

    /** The failure the test body threw: its full text and stack, each line cut at a readable length. */
    class Failure(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "the failure and its stack"
    }

    /** What the test's [StateNotes] read from its live objects when it failed or stalled. */
    class State(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "state notes"
    }

    /** What the connections of the test's testkit network did, as a file a replay reads ([FailureReplays]). */
    class Replay(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "network replay recording (both ends of each connection)"
    }

    /** The heap of the test's process when the test failed. */
    class Heap(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "heap dump"
    }

    /** A connection's datagrams as a hex dump for `text2pcap`, written for a test under the heavy capture. */
    class Packets(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = "datagrams for text2pcap (heavy capture)"
    }

    /** How many recordings of ended connections a test's limit dropped or refused. */
    class Dropped(
        override val path: String,
        val count: Long,
    ) : WrittenFile {
        override val holds: String get() = "$count recordings dropped over the limit"
    }

    /** A qlog file or TLS key log the platform wrote while the test ran. */
    class Platform(
        override val path: String,
    ) : WrittenFile {
        override val holds: String get() = PLATFORM_TRACE
    }
}

private fun phraseOf(stop: LoopStop): String =
    when (stop) {
        is LoopStop.Closed -> "closed"
        is LoopStop.PassFailed -> "stopped: a pass threw ${stop.failure}"
        is LoopStop.ThreadRefused -> "stopped: its thread was refused, ${stop.failure}"
    }

/**
 * A stopped loop's file: why it stopped, with the stack of what it threw, what it counted, and its own recording, one
 * `v1` line per event.
 */
private fun loopFileOf(loop: EndedLoop): String =
    when (val stop = loop.end) {
        is LoopStop.Closed -> "closed\n"
        is LoopStop.PassFailed -> "pass failed\n" + stop.failure.stackTraceToString()
        is LoopStop.ThreadRefused -> "thread refused\n" + stop.failure.stackTraceToString()
    } + countsAndEvents(loop.tally, loop.events)

/** A loop's counts line and its recording, one `v1` line per event. */
private fun countsAndEvents(
    t: LoopTally,
    events: List<TraceEvent>,
): String =
    buildString {
        append("counts passes=").append(t.passes).append(" waits=").append(t.waits)
        append(" received=").append(t.datagramsIn).append(" sent=").append(t.datagramsOut)
        append(" refused=").append(t.sendRefusals).append(" receiveFailures=").append(t.receiveFailures)
        append(" truncated=").append(t.datagramsTruncated)
        append(" lanesCut=").append(t.lanesCut)
        append(" startedAfterNanos=").append(t.startedAfterNanos)
        append(" longestPassNanos=").append(t.longestPassNanos).append('\n')
        for (event in events) append(event).append('\n')
    }

/** A loop that had not stopped when the test failed, as it answered: [name] and [answer], read once the asking ended. */
private class AskedLoop(
    val name: String,
    val answer: LoopAnswer,
)

/** What a running loop's file says, and how the failure names it; a loop that stopped meanwhile writes no file here. */
private sealed interface LiveFile {
    class Written(
        val text: String,
        val holds: String,
    ) : LiveFile

    data object EndKept : LiveFile
}

private fun liveFileOf(
    asked: AskedLoop,
    ended: Set<String>,
): LiveFile =
    when (val read = asked.answer.read()) {
        is LoopRead.Answered ->
            LiveFile.Written(
                "running at the failure: read from its own thread\n" + countsAndEvents(read.tally, read.events),
                "${asked.name} running",
            )
        is LoopRead.Waiting ->
            LiveFile.Written(
                "running at the failure, and its thread did not answer within $LIVE_ANSWER: it never reached its next pass\n",
                "${asked.name} running, unanswered",
            )
        is LoopRead.Stopped ->
            if (asked.name in ended) {
                LiveFile.EndKept
            } else {
                LiveFile.Written(
                    "stopped as the failure was written, before it answered; its end was not kept\n" +
                        countsAndEvents(read.tally, read.events),
                    "${asked.name} stopped as the failure was written",
                )
            }
    }

/** Each socket's line: its granted buffers and its own kernel drops. */
private fun socketsFileOf(sockets: List<OpenedSocket>): String =
    buildString {
        append("each UDP socket the test opened, read at the failure\n")
        val ports =
            sockets
                .mapNotNull {
                    PORT_OF_LABEL
                        .find(it.label)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                }.toSet()
        if (ports.isNotEmpty()) append(udpPortOwners(ports)).append('\n')
        for (socket in sockets) {
            append(socket.label).append(": ")
            val read =
                try {
                    socket.socket.read()
                } catch (failure: Exception) {
                    append("unreadable, ").append(failure).append('\n')
                    continue
                }
            when (val b = read.buffers) {
                is BuffersRead.Granted ->
                    append("receive buffer asked ${b.requestedReceive} B, granted ${b.grantedReceive} B; ")
                        .append("send buffer asked ${b.requestedSend} B, granted ${b.grantedSend} B; ")
                is BuffersRead.NotReported -> append("buffers not reported by the platform; ")
            }
            when (val d = read.drops) {
                is SocketDropsRead.Counted -> append("kernel drops for this socket: ${d.datagrams}")
                is SocketDropsRead.NotKept -> append("kernel drops for this socket: none kept by this OS (see the system-wide counters)")
            }
            append('\n')
        }
    }

/** A socket's label ends in the port it is bound to: `server :61259`. */
private val PORT_OF_LABEL = Regex(""":(\d+)$""")

/** The manifest every failed test appends its line to, beside the recordings. */
private const val MANIFEST = "manifest.jsonl"

/** What a platform trace file holds, in a failure message. */
private const val PLATFORM_TRACE = "platform trace"

/** How many files a failure message names; a test that ended more connections lists the rest by directory. */
private const val NAMED_FILES = 8

/** When a test's evidence was written: when its body failed, or while it still ran. */
internal sealed interface Moment {
    /** The manifest field that says when, with its trailing comma; none for a failure. */
    fun field(): String

    data object Failed : Moment {
        override fun field(): String = ""
    }

    /** While the body still ran, [seconds] past its start: [word] names the files and the manifest field. */
    sealed interface Running : Moment {
        val seconds: Long
        val word: String

        /** The first line of each text file it writes. */
        val header: String

        /** What the log line says happened. */
        val logged: String

        override fun field(): String = "\"$word\":\"+${seconds}s\","
    }

    /** The stall watch's bound passed. */
    class Stalled(
        override val seconds: Long,
    ) : Running {
        override val word: String get() = "stalled"
        override val header: String get() = "stalled at +$seconds s: the test body was still running when this was written\n"
        override val logged: String get() = "stalled at +$seconds s and still runs"
    }

    /** The test found its failure, for [reason], and called [captureNow] before throwing it. */
    class Detected(
        override val seconds: Long,
        val reason: String,
    ) : Running {
        override val word: String get() = "detected"
        override val header: String
            get() = "detected at +$seconds s ($reason): written where the test found its failure, before the failure cancelled anything\n"
        override val logged: String get() = "detected its failure at +$seconds s ($reason)"
    }
}

/** How long the watch waits for the threads that hold live connections to write their recordings. */
private val LIVE_ANSWER: Duration = 2.seconds

/** How often the watch looks for those answers. */
private val LIVE_POLL: Duration = 20.milliseconds

/** A test failure whose flight recordings were written: [evidence] names them, and [cause] is the failure itself. */
class RecordedFailure internal constructor(
    failure: Throwable,
    val evidence: EvidenceWritten,
) : AssertionError(linesCut(failure.toString()) + "\n" + evidence.note, failure)

/** Whether a recorded body is the outermost one of its test, and whether it started keeping. */
internal sealed interface Entry {
    class Outermost(
        val start: KeepStart,
        val running: Recorded.Running,
        /** The watch over the loops' threads while the body runs ([NoLoopWatch] when this lane does not guard). */
        val loops: LoopWatch = NoLoopWatch,
    ) : Entry

    data object Nested : Entry
}

/**
 * The flight recordings of the test that is running. Every connection that ends while a test body runs inside
 * [recordedTest] or `recordedBlocking` hands its recording here; when the outermost body fails they are written, one
 * trace file per connection, and the failure names the files. A passing test writes nothing.
 */
object TestFlights {
    private val open = AtomicInt(0)
    private val unnamed = AtomicInt(0)
    private val begunWith = AtomicReference<PlatformTraces>(PlatformTraces.None)
    private val running = AtomicReference<Recorded>(Recorded.Idle)

    /**
     * A test runner's hook: starts keeping for the test about to run. Where the platform has files and [test] is named, every
     * connection's recording is written under [flightDirectory] as the connection ends, and only a line about it stays in memory.
     */
    fun begin(test: TestName? = null) {
        FlightEvidence.limitBytes(flightLimitBytes())
        FailureReplays.begin()
        if (FlightEvidence.keep() == KeepStart.Started) spillFor(test)
        begunWith.store(platformTraces())
        KernelBaseline.ask()
        LateLoopCapture.begin(test)
    }

    /** Recordings of [test]'s connections go to files as they end, where the platform has them. */
    private fun spillFor(test: TestName?) {
        FlightEvidence.spillTo(if (test == null) null else newFlightSpill(test, flightDirectory()))
    }

    /** A test runner's hook: the test passed or was skipped, and what was kept is dropped, the files written with it. */
    fun passed() {
        FailureReplays.end()
        LateLoopCapture.end()
        FlightEvidence.discard()
    }

    /**
     * [passed], except that the files already written stay until [ParkedFlights.drop]: for a runner whose later check (the leak
     * kit settles a test's memory after it ended) may still name the test's connections.
     */
    fun passedKeeping(): ParkedFlights = FlightEvidence.park()

    /**
     * A test runner's hook: [test] failed. Writes what was kept under [flightDirectory] (a `.loop` file per stopped
     * loop, a `.trace` file per ended connection), adds the platform traces the test left (qlog files, the TLS key
     * log), appends the test's line to the manifest, and says where everything is. Where the platform can list coroutines,
     * a `.coroutines.txt` file holds those alive now; a failed recorded body adds its job tree (`.jobs.txt`) and, where
     * its coroutines were followed, each one's resumes and suspensions (`.resumes.txt`). On a device the process's
     * first failed tests dump the heap (`.hprof`).
     */
    fun failed(test: TestName): EvidenceWritten {
        LateLoopCapture.end()
        return failedFiles(test)
    }

    /**
     * [failed], for a runner that has the failure itself and the [layers] text of the test's failure ring: a failed test always
     * leaves its failure with its stack, every thread's stack and the layer facts, whether or not a connection ended during it, so
     * no failure is without a trace. A test whose recorded body failed already wrote its own files: this adds the layer facts
     * to them, as a line of their own in the manifest.
     */
    fun failed(
        test: TestName,
        failure: Throwable,
        layers: String,
    ): EvidenceWritten {
        LateLoopCapture.end()
        val ring = writeLayers(test, layers) + FailureReplays.save(test)
        if (FlightEvidence.current() is Evidence.Off) {
            if (ring.isNotEmpty()) manifest(test, EvidenceWritten.Files(ring))
            return if (ring.isEmpty()) EvidenceWritten.NoConnections else EvidenceWritten.Files(ring)
        }
        val first = writeFailure(test, failure) + writeThreadsNow(test) + ring
        return failed(test, dumpCoroutines(), JobsDump.NoRoot, ResumesDump.Unavailable("no recorded body ran"), first)
    }

    /**
     * The bundle of a test that keeps nothing of its own: its failure with the stack, every thread's stack and [layers], in the manifest.
     * For a runner whose tests drive this machinery themselves (testkit's own), where [begin] would change what they assert.
     */
    fun bundled(
        test: TestName,
        failure: Throwable,
        layers: String,
    ): EvidenceWritten {
        val files = writeFailure(test, failure) + writeThreadsNow(test) + writeLayers(test, layers) + FailureReplays.save(test)
        val evidence = if (files.isEmpty()) EvidenceWritten.NoConnections else EvidenceWritten.Files(files)
        manifest(test, evidence)
        return evidence
    }

    /** Writes [text], the failure ring's facts, as `<method>.layers.txt` in [test]'s directory under [flightDirectory]. */
    private fun writeLayers(
        test: TestName,
        text: String,
    ): List<WrittenFile> {
        val directory = flightDirectory() + "/" + test.testClass
        val path = "$directory/${test.method}.layers.txt"
        return if (makeDirectories(directory) && writeTextFile(path, text)) listOf(WrittenFile.Layers(path)) else emptyList()
    }

    /** Writes every thread's stack now as `<method>.threads.txt`, where the platform lists them. */
    private fun writeThreadsNow(test: TestName): List<WrittenFile> =
        when (val threads = dumpThreads()) {
            is ThreadsDump.Unavailable -> emptyList()
            is ThreadsDump.Taken -> {
                val directory = flightDirectory() + "/" + test.testClass
                val path = "$directory/${test.method}.threads.txt"
                if (makeDirectories(directory) &&
                    writeTextFile(path, "the test failed; every thread's stack at that moment\n" + threads.text)
                ) {
                    listOf(WrittenFile.Threads(path))
                } else {
                    emptyList()
                }
            }
        }

    private fun failedFiles(test: TestName): EvidenceWritten =
        failed(test, dumpCoroutines(), JobsDump.NoRoot, ResumesDump.Unavailable("no recorded body ran"), FailureReplays.save(test))

    /**
     * [failed], with the [coroutines], [jobs] and [resumes] a recorded body took inside the test, while its other
     * coroutines were still alive.
     */
    private fun failed(
        test: TestName,
        coroutines: CoroutineDump,
        jobs: JobsDump,
        resumes: ResumesDump,
        first: List<WrittenFile>,
    ): EvidenceWritten {
        // Nothing kept: the test's recorded body already wrote its evidence and its manifest line.
        if (FlightEvidence.current() is Evidence.Off) return EvidenceWritten.NoConnections
        val kept = FlightEvidence.release()
        val ended = kept.filterIsInstance<EndedFlight>()
        val loops = kept.filterIsInstance<EndedLoop>()
        val platform = platformTraces().changedSince(begunWith.load()).map { WrittenFile.Platform(it) }
        val written =
            writeCoroutines(test, coroutines)
                .then { writeJobs(test, jobs) }
                .then { writeResumes(test, resumes) }
                .then { writeHeap(test) }
                .then {
                    if (kept.isEmpty()) {
                        EvidenceWritten.NoConnections
                    } else {
                        val traces = ended.mapIndexed { n, flight -> TraceFile(nameOf(flight, n), flight.end, flight.events) }
                        writeLoops(test, loops, askLoops(kept), traces)
                            .then { writeTraces(test, traces) }
                            .then { writeSpilled(test, kept) }
                            .then { writeSockets(test, kept) }
                    }
                }
        val evidence =
            when (written) {
                is EvidenceWritten.Files -> EvidenceWritten.Files(first + written.files + platform)
                is EvidenceWritten.NoConnections ->
                    if (first.isEmpty() && platform.isEmpty()) written else EvidenceWritten.Files(first + platform)
                is EvidenceWritten.Unwritable -> written
            }
        manifest(test, evidence)
        return evidence
    }

    /**
     * A failed body's evidence once [seen] shows a detection took its snapshot: the loops that stopped and the
     * connections that ended, after the detection's files, which the failure names first.
     */
    private fun failedAfter(
        test: TestName,
        seen: Snapshot,
        first: List<WrittenFile>,
    ): EvidenceWritten {
        val detected =
            first +
                when (seen) {
                    is Snapshot.Taken ->
                        when (val evidence = seen.evidence) {
                            is EvidenceWritten.Files -> evidence.files
                            is EvidenceWritten.NoConnections, is EvidenceWritten.Unwritable -> emptyList()
                        }
                    is Snapshot.NotTaken, is Snapshot.Taking -> emptyList()
                }
        if (FlightEvidence.current() is Evidence.Off) {
            return if (detected.isEmpty()) {
                EvidenceWritten.NoConnections
            } else {
                EvidenceWritten
                    .Files(
                        detected,
                    )
            }
        }
        val kept = FlightEvidence.release()
        val ended = kept.filterIsInstance<EndedFlight>()
        val traces = ended.mapIndexed { n, flight -> TraceFile(nameOf(flight, n), flight.end, flight.events) }
        val written =
            writeLoops(test, kept.filterIsInstance<EndedLoop>(), askLoops(kept), traces)
                .then { writeTraces(test, traces) }
                .then { writeSpilled(test, kept) }
                .then { writeSockets(test, kept) }
        manifest(test, written)
        return when (written) {
            is EvidenceWritten.Files -> EvidenceWritten.Files(detected + written.files)
            is EvidenceWritten.NoConnections -> if (detected.isEmpty()) written else EvidenceWritten.Files(detected)
            is EvidenceWritten.Unwritable -> written
        }
    }

    /** [captureNow]: claims the running body's snapshot, freezes its trail and writes its evidence `detected`. */
    internal fun captureNow(reason: String): Captured =
        when (val now = running.load()) {
            is Recorded.Idle -> Captured.NoBody
            is Recorded.Running ->
                when (now.capture.claim()) {
                    is Claim.Lost -> Captured.Earlier
                    is Claim.Won -> {
                        now.capture.trail.freeze()
                        val evidence =
                            whileRunning(
                                now.capture,
                                Moment.Detected(
                                    now.capture.begun
                                        .elapsedNow()
                                        .inWholeSeconds,
                                    reason,
                                ),
                                LiveFlights.running(),
                            )
                        now.capture.took(evidence)
                        Captured.Taken(evidence)
                    }
                }
        }

    /** The watch's timer: [capture]'s body has run [ran], past its bound, and still runs; see [whileRunning]. */
    internal fun stalled(
        capture: BodyCapture,
        ran: Duration,
        live: List<LiveFlight>,
    ) {
        whileRunning(capture, Moment.Stalled(ran.inWholeSeconds), live)
    }

    /**
     * Writes what a failure would while [capture]'s body still runs, named `<method>.<word>.*` by [moment], without
     * taking anything kept away from the failure that may follow: the job tree and the resume trail first, then the
     * coroutines, every thread's stack and, on a device, the heap; the connections that ended and the loops that stopped
     * so far, and the recording of every connection in [live] (`live-client-<n>` / `live-server-<n>`). Its manifest line carries
     * the moment, and one log line names the files. Never fails or stops the body.
     */
    private fun whileRunning(
        capture: BodyCapture,
        moment: Moment.Running,
        live: List<LiveFlight>,
    ): EvidenceWritten {
        val test = nameOf(capture.site)
        val stem = "${test.method}.${moment.word}"
        val jobs = JobsDump.Walked(moment.header + jobTreeOf(capture.root).text)
        val resumes = headed(capture.trail.dump(), moment)
        val kept = FlightEvidence.kept()
        val ended = kept.filterIsInstance<EndedFlight>()
        val traces = ended.mapIndexed { n, flight -> TraceFile(nameOf(flight, n), flight.end, flight.events) } + liveTraces(live)
        val platform = platformTraces().changedSince(begunWith.load()).map { WrittenFile.Platform(it) }
        val written =
            writeState(test, moment.header, stem)
                .then { writeCoroutines(test, headed(dumpCoroutines(), moment), stem) }
                .then { writeThreads(test, dumpThreads(), moment, stem) }
                .then { writeJobs(test, jobs, stem) }
                .then { writeResumes(test, resumes, stem) }
                .then { writeHeap(test, stem) }
                .then { writeLoops(test, kept.filterIsInstance<EndedLoop>(), askLoops(kept), traces, stem) }
                .then { writeTraces(test, traces, stem) }
                .then { writeSpilled(test, kept, stem) }
                .then { writeSockets(test, kept, stem) }
        val evidence =
            when (written) {
                is EvidenceWritten.Files -> EvidenceWritten.Files(written.files + platform)
                is EvidenceWritten.NoConnections -> if (platform.isEmpty()) written else EvidenceWritten.Files(platform)
                is EvidenceWritten.Unwritable -> written
            }
        manifest(test, evidence, moment)
        val files =
            when (evidence) {
                is EvidenceWritten.Files -> evidence.paths.joinToString(", ")
                is EvidenceWritten.NoConnections, is EvidenceWritten.Unwritable -> evidence.note
            }
        println("core-flight: ${test.testClass}.${test.method} ${moment.logged}; evidence: $files")
        return evidence
    }

    /** Every live connection's recording: each asked at once, then read once its holder answered or [LIVE_ANSWER] passed. */
    private fun liveTraces(live: List<LiveFlight>): List<TraceFile> {
        val asked = live.map { it to it.ask() }
        val until = TimeSource.Monotonic.markNow() + LIVE_ANSWER
        while (asked.any { (_, answer) -> answer.read() is LiveRead.Waiting } && until.hasNotPassedNow()) pauseWatchThread(LIVE_POLL)
        return asked.mapIndexed { n, (flight, answer) ->
            val side =
                when (flight.side) {
                    FlightSide.Client -> "client"
                    FlightSide.Server -> "server"
                }
            when (val read = answer.read()) {
                is LiveRead.Answered -> TraceFile("live-$side-$n", "live, ${read.state}", read.events)
                is LiveRead.Waiting ->
                    TraceFile(
                        "live-$side-$n",
                        "live, ${read.state}; its holder did not answer within $LIVE_ANSWER: op trail only",
                        read.events,
                    )
            }
        }
    }

    private fun headed(
        dump: CoroutineDump,
        moment: Moment.Running,
    ): CoroutineDump =
        when (dump) {
            is CoroutineDump.Taken -> CoroutineDump.Taken(moment.header + dump.text)
            is CoroutineDump.Empty, is CoroutineDump.Unavailable -> dump
        }

    private fun headed(
        dump: ResumesDump,
        moment: Moment.Running,
    ): ResumesDump =
        when (dump) {
            is ResumesDump.Taken -> ResumesDump.Taken(moment.header + dump.text)
            is ResumesDump.Empty, is ResumesDump.Unavailable -> dump
        }

    /** Writes [threads] as `<stem>.threads.txt` in [test]'s directory under [flightDirectory], where the platform lists them. */
    private fun writeThreads(
        test: TestName,
        threads: ThreadsDump,
        moment: Moment.Running,
        stem: String,
    ): EvidenceWritten =
        when (threads) {
            is ThreadsDump.Unavailable -> EvidenceWritten.NoConnections
            is ThreadsDump.Taken -> {
                val directory = flightDirectory() + "/" + test.testClass
                val path = "$directory/$stem.threads.txt"
                if (makeDirectories(directory) && writeTextFile(path, moment.header + threads.text)) {
                    EvidenceWritten.Files(listOf(WrittenFile.Threads(path)))
                } else {
                    EvidenceWritten.Unwritable(filePathOf(directory))
                }
            }
        }

    /** Writes [failure]'s text and stack as `<method>.failure.txt` in [test]'s directory under [flightDirectory]. */
    private fun writeFailure(
        test: TestName,
        failure: Throwable,
    ): List<WrittenFile> {
        val directory = flightDirectory() + "/" + test.testClass
        val path = "$directory/${test.method}.failure.txt"
        val written = makeDirectories(directory) && writeTextFile(path, linesCut(failure.stackTraceToString()))
        return if (written) listOf(WrittenFile.Failure(path)) else emptyList()
    }

    /** Writes what the [StateNotes] read now as `<stem>.state.txt`, headed by [header], when the test added any. */
    private fun writeState(
        test: TestName,
        header: String,
        stem: String = test.method,
    ): EvidenceWritten {
        val notes = StateNotes.readAll()
        if (notes.isEmpty()) return EvidenceWritten.NoConnections
        val directory = flightDirectory() + "/" + test.testClass
        val path = "$directory/$stem.state.txt"
        return if (makeDirectories(directory) && writeTextFile(path, header + notes)) {
            EvidenceWritten.Files(listOf(WrittenFile.State(path)))
        } else {
            EvidenceWritten.Unwritable(filePathOf(directory))
        }
    }

    /** Writes [coroutines] as `<method>.coroutines.txt` in [test]'s directory under [flightDirectory], when there are any. */
    private fun writeCoroutines(
        test: TestName,
        coroutines: CoroutineDump,
        stem: String = test.method,
    ): EvidenceWritten =
        when (coroutines) {
            is CoroutineDump.Empty, is CoroutineDump.Unavailable -> EvidenceWritten.NoConnections
            is CoroutineDump.Taken -> {
                val directory = flightDirectory() + "/" + test.testClass
                val path = "$directory/$stem.coroutines.txt"
                if (makeDirectories(directory) && writeTextFile(path, coroutines.text)) {
                    EvidenceWritten.Files(listOf(WrittenFile.Coroutines(path)))
                } else {
                    EvidenceWritten.Unwritable(filePathOf(directory))
                }
            }
        }

    /** Writes [jobs] as `<method>.jobs.txt` in [test]'s directory under [flightDirectory], when a root was walked. */
    private fun writeJobs(
        test: TestName,
        jobs: JobsDump,
        stem: String = test.method,
    ): EvidenceWritten =
        when (jobs) {
            is JobsDump.NoRoot -> EvidenceWritten.NoConnections
            is JobsDump.Walked -> {
                val directory = flightDirectory() + "/" + test.testClass
                val path = "$directory/$stem.jobs.txt"
                if (makeDirectories(directory) && writeTextFile(path, jobs.text)) {
                    EvidenceWritten.Files(listOf(WrittenFile.Jobs(path)))
                } else {
                    EvidenceWritten.Unwritable(filePathOf(directory))
                }
            }
        }

    /** Writes [resumes] as `<method>.resumes.txt` in [test]'s directory under [flightDirectory], when coroutines were followed. */
    private fun writeResumes(
        test: TestName,
        resumes: ResumesDump,
        stem: String = test.method,
    ): EvidenceWritten =
        when (resumes) {
            is ResumesDump.Empty, is ResumesDump.Unavailable -> EvidenceWritten.NoConnections
            is ResumesDump.Taken -> {
                val directory = flightDirectory() + "/" + test.testClass
                val path = "$directory/$stem.resumes.txt"
                if (makeDirectories(directory) && writeTextFile(path, resumes.text)) {
                    EvidenceWritten.Files(listOf(WrittenFile.Resumes(path)))
                } else {
                    EvidenceWritten.Unwritable(filePathOf(directory))
                }
            }
        }

    /** Dumps the heap as `<method>.hprof` in [test]'s directory under [flightDirectory], where the platform takes one. */
    private fun writeHeap(
        test: TestName,
        stem: String = test.method,
    ): EvidenceWritten {
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(filePathOf(directory))
        return when (val heap = dumpHeap(stem, directory)) {
            is HeapDump.Written -> EvidenceWritten.Files(listOf(WrittenFile.Heap(heap.path)))
            is HeapDump.NotTaken -> EvidenceWritten.NoConnections
        }
    }

    /**
     * Writes each of [loops] as `<method>.<loop>.loop` in [test]'s directory under [flightDirectory], and, when any
     * of them or of [traces] handed a datagram to a socket, `<method>.handoffs.txt`: each datagram's write → hand-off
     * gap ([HandOffReport]). Says where.
     */
    private fun writeLoops(
        test: TestName,
        loops: List<EndedLoop>,
        live: List<AskedLoop>,
        traces: List<TraceFile>,
        stem: String = test.method,
    ): EvidenceWritten {
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(filePathOf(directory))
        val files = ArrayList<WrittenFile>(loops.size + live.size + 1)
        for (loop in loops) {
            val path = "$directory/$stem.${loop.name}.loop"
            if (!writeTextFile(path, loopFileOf(loop))) return EvidenceWritten.Unwritable(filePathOf(directory))
            files += WrittenFile.Loop(path, loop.name, loop.end)
        }
        val ended = loops.mapTo(HashSet()) { it.name }
        val running = ArrayList<Recording>(live.size)
        for (asked in live) {
            when (val file = liveFileOf(asked, ended)) {
                is LiveFile.EndKept -> Unit
                is LiveFile.Written -> {
                    val path = "$directory/$stem.${asked.name}.loop"
                    if (!writeTextFile(path, file.text)) return EvidenceWritten.Unwritable(filePathOf(directory))
                    files += WrittenFile.LiveLoop(path, file.holds)
                }
            }
            when (val read = asked.answer.read()) {
                is LoopRead.Answered -> running += Recording(asked.name, read.events)
                is LoopRead.Stopped -> if (asked.name !in ended) running += Recording(asked.name, read.events)
                is LoopRead.Waiting -> Unit
            }
        }
        val recordings = loops.map { Recording(it.name, it.events) } + running + traces.map { Recording(it.label, it.events) }
        if (recordings.any { r -> r.events.any { it is TraceEvent.HandOff } }) {
            val path = "$directory/$stem.handoffs.txt"
            if (!writeTextFile(path, HandOffReport.of(recordings))) return EvidenceWritten.Unwritable(filePathOf(directory))
            files += WrittenFile.HandOffs(path)
        }
        return EvidenceWritten.Files(files)
    }

    /**
     * Each loop [kept] lists as started, asked at once from this thread, then left to answer until each did or
     * [LIVE_ANSWER] passed: a loop that stopped answers at once, and its end is written from what was kept.
     */
    private fun askLoops(kept: List<KeptRecord>): List<AskedLoop> {
        val asked = kept.filterIsInstance<StartedLoop>().map { AskedLoop(it.name, it.loop.ask()) }
        val until = TimeSource.Monotonic.markNow() + LIVE_ANSWER
        while (asked.any { it.answer.read() is LoopRead.Waiting } && until.hasNotPassedNow()) pauseWatchThread(LIVE_POLL)
        return asked
    }

    /**
     * When the test opened a UDP socket: `<stem>.sockets.txt`, each socket's granted buffers and own kernel drops, and
     * `<stem>.kernel-udp.txt`, the system-wide counters' change since the test began beside what else ran.
     */
    private fun writeSockets(
        test: TestName,
        kept: List<KeptRecord>,
        stem: String = test.method,
    ): EvidenceWritten {
        val sockets = kept.filterIsInstance<OpenedSocket>()
        if (sockets.isEmpty()) return EvidenceWritten.NoConnections
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(filePathOf(directory))
        val socketsPath = "$directory/$stem.sockets.txt"
        if (!writeTextFile(socketsPath, socketsFileOf(sockets))) return EvidenceWritten.Unwritable(filePathOf(directory))
        val kernelPath = "$directory/$stem.kernel-udp.txt"
        val kernel = kernelCountersFileNow(concurrentContext())
        if (!writeTextFile(kernelPath, kernel)) return EvidenceWritten.Unwritable(filePathOf(directory))
        return EvidenceWritten.Files(listOf(WrittenFile.Sockets(socketsPath), WrittenFile.Kernel(kernelPath)))
    }

    /**
     * The recordings that were written as their connections ended, named in the bundle where they are, and when the limit
     * dropped any, `<stem>.flights-dropped.txt` with how many.
     */
    private fun writeSpilled(
        test: TestName,
        kept: List<KeptRecord>,
        stem: String = test.method,
    ): EvidenceWritten {
        val files = ArrayList<WrittenFile>()
        for (flight in kept.filterIsInstance<SpilledFlight>()) files += WrittenFile.Trace(flight.path.text, flight.label, flight.end)
        val dropped = kept.filterIsInstance<FlightsDropped>().firstOrNull()
        if (dropped != null) {
            val directory = flightDirectory() + "/" + test.testClass
            if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(filePathOf(directory))
            val path = "$directory/$stem.flights-dropped.txt"
            val text =
                "${dropped.count} recording(s) of ended connections dropped, the oldest of the ordinary ends first, because the ones " +
                    "kept passed ${dropped.limitBytes} bytes; the newest and every one that ended in an error were kept.\n" +
                    "${dropped.refused} more were not written because the writer's queue was full.\n"
            if (!writeTextFile(path, text)) return EvidenceWritten.Unwritable(filePathOf(directory))
            files += WrittenFile.Dropped(path, dropped.count + dropped.refused)
        }
        return if (files.isEmpty()) EvidenceWritten.NoConnections else EvidenceWritten.Files(files)
    }

    /** These files followed by what [next] wrote, or the first directory that could not be written. */
    private inline fun EvidenceWritten.then(next: () -> EvidenceWritten): EvidenceWritten =
        when (this) {
            is EvidenceWritten.Unwritable -> this
            is EvidenceWritten.NoConnections -> next()
            is EvidenceWritten.Files ->
                when (val after = next()) {
                    is EvidenceWritten.Files -> EvidenceWritten.Files(files + after.files)
                    is EvidenceWritten.NoConnections -> this
                    is EvidenceWritten.Unwritable -> after
                }
        }

    /**
     * Appends one line to `manifest.jsonl` under [flightDirectory]: `{"test":"Class.method","lane":…,"files":[…]}`, the
     * files relative to the repository root. One line per failed test, appended in one write, so concurrent writers never
     * interleave.
     */
    private fun manifest(
        test: TestName,
        evidence: EvidenceWritten,
        moment: Moment = Moment.Failed,
    ) {
        val files =
            when (evidence) {
                is EvidenceWritten.Files -> evidence.paths.map { repoRelative(it.text) }
                is EvidenceWritten.NoConnections, is EvidenceWritten.Unwritable -> emptyList()
            }
        val line =
            "{\"test\":${json("${test.testClass}.${test.method}")},\"lane\":${json(flightLane())}," +
                moment.field() + "\"files\":[${files.joinToString(",") { json(it) }}]}\n"
        if (makeDirectories(flightDirectory())) appendText(flightDirectory() + "/" + MANIFEST, line)
    }

    private fun json(text: String): String {
        val out = StringBuilder("\"")
        for (c in text) {
            when {
                c == '"' || c == '\\' -> out.append('\\').append(c)
                c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        return out.append('"').toString()
    }

    /** Writes each of [traces] as `<method>.<label>.trace` in [test]'s directory under [flightDirectory] and says where. */
    fun writeTraces(
        test: TestName,
        traces: List<TraceFile>,
    ): EvidenceWritten = writeTraces(test, traces, test.method)

    private fun writeTraces(
        test: TestName,
        traces: List<TraceFile>,
        stem: String,
    ): EvidenceWritten {
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(filePathOf(directory))
        val files = ArrayList<WrittenFile>(traces.size)
        for (trace in traces) {
            val path = "$directory/$stem.${trace.label}.trace"
            if (!writeTextFile(path, linesOf(trace.events))) return EvidenceWritten.Unwritable(filePathOf(directory))
            files += WrittenFile.Trace(path, trace.label, trace.holds)
        }
        when (captureOf(test)) {
            is Capture.Normal -> Unit
            is Capture.Heavy ->
                for (trace in traces) {
                    val dump = packetDumpOf(trace.label, trace.events) ?: continue
                    val path = "$directory/$stem.${trace.label}.packets.txt"
                    if (!writeTextFile(path, dump)) return EvidenceWritten.Unwritable(filePathOf(directory))
                    files += WrittenFile.Packets(path)
                }
        }
        return EvidenceWritten.Files(files)
    }

    /**
     * Runs [body] as one recorded test body; [site] was made by the call the test made, so its stack names the test.
     * Only the outermost body of a test writes: a nested one's failure passes through unchanged to it.
     */
    internal inline fun <T> around(
        site: Throwable,
        root: Job,
        trail: ResumeTrail,
        watch: WatchHold,
        body: () -> T,
    ): T {
        // A test fails on an engine that answers a failure its verb does not name (the one place: io's UnnamedFailures).
        @OptIn(com.ditchoom.io.InternalIoApi::class)
        com.ditchoom.io.UnnamedFailures
            .failTests()
        val entry = enter(BodyCapture(site, root, trail), watch)
        try {
            return body().also {
                loopsChecked(entry)
                exit(entry)
            }
        } catch (failure: Throwable) {
            throw failedIn(entry, failure)
        }
    }

    internal fun enter(
        capture: BodyCapture,
        watch: WatchHold,
    ): Entry =
        if (open.fetchAndIncrement() == 0) {
            FlightEvidence.limitBytes(flightLimitBytes())
            val start = FlightEvidence.keep()
            if (start == KeepStart.Started) {
                FailureReplays.begin()
                spillFor((testNameOf(capture.site) as? SiteName.Found)?.name)
                begunWith.store(platformTraces())
                KernelBaseline.ask()
            }
            val now = Recorded.Running(capture)
            running.store(now)
            watch.hold(StallWatch.arm(capture), now)
            // A loop's thread found blocked cancels the body at once: the test fails there, not on some later hang.
            val loops =
                if (loopGuardDefault()) {
                    beginLoopWatch { capture.root.cancel(kotlinx.coroutines.CancellationException("a loop's thread is blocked")) }
                } else {
                    NoLoopWatch
                }
            Entry.Outermost(start, now, loops)
        } else {
            Entry.Nested
        }

    /** The runner of [body] returned: [captureNow] finds no body until the next one enters. */
    internal fun left(body: Recorded) {
        when (body) {
            is Recorded.Idle -> Unit
            is Recorded.Running -> running.compareAndSet(body, Recorded.Idle)
        }
    }

    internal fun exit(entry: Entry) {
        open.decrementAndFetch()
        when (entry) {
            is Entry.Nested -> Unit
            is Entry.Outermost -> {
                StateNotes.clear()
                when (entry.start) {
                    KeepStart.Started -> passed()
                    KeepStart.Joined -> Unit
                }
            }
        }
    }

    /** The body returned: blocking work seen on a loop's thread while it ran fails the test, with the stack and the loop's name. */
    internal fun loopsChecked(entry: Entry) {
        if (entry !is Entry.Outermost) return
        val found = entry.loops.end()
        if (found.isNotEmpty()) throw LoopBlockingError(found)
    }

    internal fun failedIn(
        entry: Entry,
        failure: Throwable,
    ): Throwable {
        if (entry is Entry.Outermost && failure !is LoopBlockingError) {
            val found = entry.loops.end()
            if (found.isNotEmpty()) {
                // The blocked loop is the cause; what the body then threw (a cancellation, a timeout) is its aftermath.
                return failedIn(entry, LoopBlockingError(found).also { it.addSuppressed(failure) })
            }
        }
        if (isTestAbort(failure) || failure is RecordedFailure) {
            exit(entry)
            return failure
        }
        open.decrementAndFetch()
        return when (entry) {
            is Entry.Nested -> failure
            is Entry.Outermost -> {
                val capture = entry.running.capture
                val test = nameOf(capture.site)
                val state =
                    when (val written = writeState(test, "read when the test body threw\n")) {
                        is EvidenceWritten.Files -> written.files
                        is EvidenceWritten.NoConnections, is EvidenceWritten.Unwritable -> emptyList()
                    }
                StateNotes.clear()
                val first = writeFailure(test, failure) + state + FailureReplays.save(test)
                val evidence =
                    when (val claim = capture.claim()) {
                        // No detection took it: the body's children are cancelled by now, and this is the aftermath.
                        is Claim.Won -> failed(test, dumpCoroutines(), jobTreeOf(capture.root), capture.trail.dump(), first)
                        is Claim.Lost -> failedAfter(test, claim.seen, first)
                    }
                RecordedFailure(failure, evidence)
            }
        }
    }

    internal fun nameOf(site: Throwable): TestName =
        when (val read = testNameOf(site)) {
            is SiteName.Found -> read.name
            is SiteName.Unread -> TestName("unnamed", "test-${unnamed.fetchAndIncrement()}")
        }

    private fun nameOf(
        flight: EndedFlight,
        n: Int,
    ) = when (flight.side) {
        FlightSide.Client -> "client-$n"
        FlightSide.Server -> "server-$n"
    }

    private fun linesOf(events: List<TraceEvent>): String {
        val text = StringBuilder()
        for (event in events) text.append(event.toString()).append('\n')
        return text.toString()
    }
}

/**
 * [runTest] for a test body whose connections' flight recordings are written when it fails; the failure is a
 * [RecordedFailure] that names the files.
 */
fun recordedTest(
    context: CoroutineContext = EmptyCoroutineContext,
    body: suspend TestScope.() -> Unit,
): TestResult {
    installCoroutineProbes()
    val site = Throwable()
    val trail = startResumeTrail(trailEventsOf(context))
    val watch = WatchHold()
    try {
        return runTest(context + trail.element) { TestFlights.around(site, coroutineContext.job, trail, watch) { body() } }
    } finally {
        watch.end()
    }
}

/** [recordedTest] with runTest's [timeout]. */
fun recordedTest(
    context: CoroutineContext = EmptyCoroutineContext,
    timeout: Duration,
    body: suspend TestScope.() -> Unit,
): TestResult {
    installCoroutineProbes()
    val site = Throwable()
    val trail = startResumeTrail(trailEventsOf(context))
    val watch = WatchHold()
    try {
        return runTest(context + trail.element, timeout) { TestFlights.around(site, coroutineContext.job, trail, watch) { body() } }
    } finally {
        watch.end()
    }
}

/**
 * [recordedTest] for a body that runs on virtual time and records its inputs in [replay]: when it fails, the recording is
 * written with the other evidence and the failure names the file and the line that plays it ([ReplayRecorded]).
 */
@ExperimentalSansIoApi
@RecordsRealBytes
fun recordedTest(
    replay: ReplayEvidence,
    context: CoroutineContext = EmptyCoroutineContext,
    body: suspend TestScope.() -> Unit,
): TestResult {
    installCoroutineProbes()
    val site = Throwable()
    val trail = startResumeTrail(trailEventsOf(context))
    val watch = WatchHold()
    try {
        return runTest(context + trail.element) {
            TestFlights.around(site, coroutineContext.job, trail, watch) { aroundReplay(replay, site) { body() } }
        }
    } finally {
        watch.end()
    }
}

/** [recordedTest] with a [replay] recording, and runTest's [timeout]. */
@ExperimentalSansIoApi
@RecordsRealBytes
fun recordedTest(
    replay: ReplayEvidence,
    context: CoroutineContext = EmptyCoroutineContext,
    timeout: Duration,
    body: suspend TestScope.() -> Unit,
): TestResult {
    installCoroutineProbes()
    val site = Throwable()
    val trail = startResumeTrail(trailEventsOf(context))
    val watch = WatchHold()
    try {
        return runTest(context + trail.element, timeout) {
            TestFlights.around(site, coroutineContext.job, trail, watch) { aroundReplay(replay, site) { body() } }
        }
    } finally {
        watch.end()
    }
}

/** Every thread's stack, where the platform lists them. */
internal sealed interface ThreadsDump {
    class Taken(
        val text: String,
    ) : ThreadsDump

    class Unavailable(
        val reason: String,
    ) : ThreadsDump
}

/** Every thread's stack now. */
internal expect fun dumpThreads(): ThreadsDump

/** Pauses the stall watch's own thread for [pause]. */
internal expect fun pauseWatchThread(pause: Duration)

/** Where failed tests' flight recordings go on this platform. */
internal expect fun flightDirectory(): String

/**
 * Where [test]'s connections' recordings are written as they end, under [directory], or null where this platform has no files
 * to write to, or the spill is off for the task (`core.flight.spill=off`: allocation, speed and Lincheck tasks).
 */
internal expect fun newFlightSpill(
    test: TestName,
    directory: String,
): FlightSpill?

/** The most bytes of connection recordings a test keeps (`core.flight.limit.bytes`), the oldest ordinary ones dropped first. */
internal expect fun flightLimitBytes(): Long

/** Creates [path] and its parents; false when it could not be created. */
internal expect fun makeDirectories(path: String): Boolean

/** Writes [text] to [path]; false when it could not be written. */
internal expect fun writeTextFile(
    path: String,
    text: String,
): Boolean

/** Writes [bytes] (from position to limit, not moved) to [path]; false when it could not be written. */
internal expect fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean

/** The file [path] in a buffer of [memory]. @throws RecordingFileUnreadable when it cannot be read. */
internal expect fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer

/** Appends [text] to [path] in one write; false when it could not be written. */
internal expect fun appendText(
    path: String,
    text: String,
): Boolean

/** [path] relative to the repository root (`core.flight.root` / `CORE_FLIGHT_ROOT`, else the working directory). */
internal expect fun repoRelative(path: String): String

/** The CI lane and test task this process runs for (`core.flight.lane` / `CORE_FLIGHT_LANE`, else `GITHUB_JOB`). */
internal expect fun flightLane(): String

/** Whether [failure] is the test framework's skip (an assumption that did not hold), which is not a failure. */
internal expect fun isTestAbort(failure: Throwable): Boolean

/** What a call site's stack says about the test that made it. */
internal sealed interface SiteName {
    class Found(
        val name: TestName,
    ) : SiteName

    /** This platform's stack does not name the test. */
    data object Unread : SiteName
}

/** The test whose call made [site]: the outermost test-class frame of its stack. */
internal expect fun testNameOf(site: Throwable): SiteName

/** The outermost frame among [frames] (`Class` and `method`, innermost first) whose class is a test class. */
internal fun outermostTestFrame(frames: List<Pair<String, String>>): SiteName {
    val frame =
        frames.lastOrNull { (owner, _) ->
            val simple = owner.substringAfterLast('.')
            '$' !in owner && TEST_CLASS.any { simple.endsWith(it) } && FRAMEWORK.none { owner.startsWith(it) }
        } ?: return SiteName.Unread
    return SiteName.Found(TestName(frame.first.substringAfterLast('.'), frame.second))
}

private val TEST_CLASS = listOf("Test", "Tests", "Suite")
private val FRAMEWORK = listOf("kotlin.", "kotlinx.", "java.", "jdk.", "sun.", "org.junit.", "junit.", "org.gradle.", "androidx.test.")
