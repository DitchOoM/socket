@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.testkit.flight

import com.ditchoom.socket.testkit.trace.EndedFlight
import com.ditchoom.socket.testkit.trace.Evidence
import com.ditchoom.socket.testkit.trace.FlightEvidence
import com.ditchoom.socket.testkit.trace.FlightSide
import com.ditchoom.socket.testkit.trace.KeepStart
import com.ditchoom.socket.testkit.trace.TraceEvent
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime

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

    /** The trace files written, in [paths], each with what it holds in [holds] (how its connection ended). */
    class Files(
        val paths: List<String>,
        val holds: List<String>,
    ) : EvidenceWritten {
        override val note: String
            get() {
                val named = paths.indices.take(NAMED_FILES).joinToString("\n  ") { "${paths[it]} (${holds[it]})" }
                val more = paths.size - NAMED_FILES
                return "flight recordings (${paths.size} files):\n  $named" + if (more > 0) "\n  and $more more beside them" else ""
            }
    }

    /** No connection ended while the test ran. */
    data object NoConnections : EvidenceWritten {
        override val note: String get() = "flight recordings: no connection ended during the test"
    }

    /** [directory] could not be written. */
    class Unwritable(
        val directory: String,
    ) : EvidenceWritten {
        override val note: String get() = "flight recordings: could not write under $directory"
    }
}

/** The manifest every failed test appends its line to, beside the recordings. */
private const val MANIFEST = "manifest.jsonl"

/** What a platform trace file holds, in a failure message. */
private const val PLATFORM_TRACE = "platform trace"

/** How many files a failure message names; a test that ended more connections lists the rest by directory. */
private const val NAMED_FILES = 8

/** A test failure whose flight recordings were written: [evidence] names them, and [cause] is the failure itself. */
class RecordedFailure(
    failure: Throwable,
    val evidence: EvidenceWritten,
) : AssertionError(failure.toString() + "\n" + evidence.note, failure)

/** Whether a recorded body is the outermost one of its test, and whether it started keeping. */
internal sealed interface Entry {
    class Outermost(
        val start: KeepStart,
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
    private val begunAt = AtomicLong(0L)

    /** A test runner's hook: starts keeping for the test about to run. */
    fun begin(): KeepStart = FlightEvidence.keep().also { begunAt.store(epochMillis()) }

    /** A test runner's hook: the test passed or was skipped, and what was kept is dropped. */
    fun passed() {
        FlightEvidence.release()
    }

    /**
     * A test runner's hook: [test] failed. Writes what was kept under [flightDirectory], adds the platform traces the
     * test left (qlog files, the TLS key log), appends the test's line to the manifest, and says where everything is.
     */
    fun failed(test: TestName): EvidenceWritten {
        // Nothing kept: the test's recorded body already wrote its evidence and its manifest line.
        if (FlightEvidence.current() is Evidence.Off) return EvidenceWritten.NoConnections
        val ended = FlightEvidence.release()
        val platform = platformTracesSince(begunAt.load())
        val written =
            if (ended.isEmpty()) {
                EvidenceWritten.NoConnections
            } else {
                writeTraces(test, ended.mapIndexed { n, flight -> TraceFile(nameOf(flight, n), flight.end, flight.events) })
            }
        val evidence =
            when (written) {
                is EvidenceWritten.Files -> EvidenceWritten.Files(written.paths + platform, written.holds + platform.map { PLATFORM_TRACE })
                is EvidenceWritten.NoConnections ->
                    if (platform.isEmpty()) written else EvidenceWritten.Files(platform, platform.map { PLATFORM_TRACE })
                is EvidenceWritten.Unwritable -> written
            }
        manifest(test, evidence)
        return evidence
    }

    /**
     * Appends one line to `manifest.jsonl` under [flightDirectory]: `{"test":"Class.method","lane":…,"files":[…]}`, the
     * files relative to the repository root. One line per failed test, appended in one write, so concurrent writers never
     * interleave.
     */
    private fun manifest(
        test: TestName,
        evidence: EvidenceWritten,
    ) {
        val files =
            when (evidence) {
                is EvidenceWritten.Files -> evidence.paths.map(::repoRelative)
                is EvidenceWritten.NoConnections, is EvidenceWritten.Unwritable -> emptyList()
            }
        val line =
            "{\"test\":${json("${test.testClass}.${test.method}")},\"lane\":${json(flightLane())}," +
                "\"files\":[${files.joinToString(",") { json(it) }}]}\n"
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
    ): EvidenceWritten {
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return EvidenceWritten.Unwritable(directory)
        val paths = ArrayList<String>(traces.size)
        for (trace in traces) {
            val path = "$directory/${test.method}.${trace.label}.trace"
            if (!writeTextFile(path, linesOf(trace.events))) return EvidenceWritten.Unwritable(directory)
            paths += path
        }
        return EvidenceWritten.Files(paths, traces.map { it.holds })
    }

    /**
     * Runs [body] as one recorded test body; [site] was made by the call the test made, so its stack names the test.
     * Only the outermost body of a test writes: a nested one's failure passes through unchanged to it.
     */
    internal inline fun <T> around(
        site: Throwable,
        body: () -> T,
    ): T {
        val entry = enter()
        try {
            return body().also { exit(entry) }
        } catch (failure: Throwable) {
            throw failedIn(entry, site, failure)
        }
    }

    internal fun enter(): Entry =
        if (open.fetchAndIncrement() == 0) {
            val start = FlightEvidence.keep()
            if (start == KeepStart.Started) begunAt.store(epochMillis())
            Entry.Outermost(start)
        } else {
            Entry.Nested
        }

    internal fun exit(entry: Entry) {
        open.decrementAndFetch()
        when (entry) {
            is Entry.Nested -> Unit
            is Entry.Outermost ->
                when (entry.start) {
                    KeepStart.Started -> passed()
                    KeepStart.Joined -> Unit
                }
        }
    }

    internal fun failedIn(
        entry: Entry,
        site: Throwable,
        failure: Throwable,
    ): Throwable {
        if (isTestAbort(failure) || failure is RecordedFailure) {
            exit(entry)
            return failure
        }
        open.decrementAndFetch()
        return when (entry) {
            is Entry.Nested -> failure
            is Entry.Outermost -> RecordedFailure(failure, failed(nameOf(site)))
        }
    }

    private fun nameOf(site: Throwable): TestName =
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
    val site = Throwable()
    return runTest(context) { TestFlights.around(site) { body() } }
}

/** [recordedTest] with runTest's [timeout]. */
fun recordedTest(
    context: CoroutineContext = EmptyCoroutineContext,
    timeout: Duration,
    body: suspend TestScope.() -> Unit,
): TestResult {
    val site = Throwable()
    return runTest(context, timeout) { TestFlights.around(site) { body() } }
}

/** Where failed tests' flight recordings go on this platform. */
internal expect fun flightDirectory(): String

/** Creates [path] and its parents; false when it could not be created. */
internal expect fun makeDirectories(path: String): Boolean

/** Writes [text] to [path]; false when it could not be written. */
internal expect fun writeTextFile(
    path: String,
    text: String,
): Boolean

/** Appends [text] to [path] in one write; false when it could not be written. */
internal expect fun appendText(
    path: String,
    text: String,
): Boolean

/** [path] relative to the repository root (`core.flight.root` / `CORE_FLIGHT_ROOT`, else the working directory). */
internal expect fun repoRelative(path: String): String

/** The CI lane and test task this process runs for (`core.flight.lane` / `CORE_FLIGHT_LANE`, else `GITHUB_JOB`). */
internal expect fun flightLane(): String

/** The qlog files and TLS key log this process wrote since [epochMillis]: the per-connection traces a lane switched on. */
internal expect fun platformTracesSince(epochMillis: Long): List<String>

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

@OptIn(ExperimentalTime::class)
private fun epochMillis(): Long = Clock.System.now().toEpochMilliseconds()
