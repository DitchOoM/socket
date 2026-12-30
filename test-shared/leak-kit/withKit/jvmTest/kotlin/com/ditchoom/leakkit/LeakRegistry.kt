@file:OptIn(ExperimentalAtomicApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.leakkit

import com.ditchoom.buffer.testkit.Capture
import com.ditchoom.buffer.testkit.Origin
import com.ditchoom.buffer.testkit.OutRun
import com.ditchoom.buffer.testkit.TrackingBufferFactory
import com.ditchoom.buffer.testkit.tracked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.Ended
import com.ditchoom.transport.TransportConfig
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The leak kit is on: this config, with its own tracked factory in place of the one it had. Every buffer a connection, server
 * or listener made from it takes is counted and named by where it was taken. The name is the module and a number
 * (`tcp#3`, `quic#12`). A test that makes a config makes a new one, so each `leaked()` gives each connection its own name unless
 * the test shares the config on purpose.
 */
internal object JvmLeakHook : LeakKitHook {
    override fun wrap(config: TransportConfig): TransportConfig {
        if (config.bufferFactory is TrackingBufferFactory) return config
        val entry = LeakRegistry.open(kindOfCaller(), config.bufferFactory)
        // A connection of this config that publishes its end is counted: only a hold of an entry whose connection ended is a leak.
        // QUIC's end is a type of its own module, which not every module with the kit depends on, so it is known by its name.
        val ends = Observer { if (it is Ended || it::class.simpleName == "QuicEnded") entry.noteEnd() }
        return config.withBufferFactory(entry.factory).observe(AllLayers.Info, ends)
    }

    override fun memory(): com.ditchoom.buffer.BufferFactory =
        LeakRegistry.open(kindOfCaller(), TransportConfig.Default.bufferFactory).factory
}

/** One tracked factory: what a config of one test hands to what it opens. */
class LeakEntry internal constructor(
    val name: String,
    val scope: String,
    val factory: TrackingBufferFactory,
) {
    private val ends = AtomicInt(0)
    private val opened = TimeSource.Monotonic.markNow()

    /** How long ago this entry's config was made. */
    val age: Duration get() = opened.elapsedNow()

    internal fun noteEnd() {
        ends.fetchAndAdd(1)
    }

    /** True once a connection of this entry's config published its end; memory-only entries (a listener's, a lent channel's) never say. */
    val sawEnd: Boolean get() = ends.load() > 0
}

/** What a settled entry holds. */
class LeakFinding internal constructor(
    val entry: LeakEntry,
    val kind: Kind,
    val runs: List<OutRun>,
    /** Real time from the test's end until the last buffer came back; for [Kind.Leaked], how long was waited. */
    val waited: Duration,
    /** How old the entry's config was when its test ended. */
    val age: Duration,
) {
    enum class Kind { Leaked, LateGiveBack, LoopHeld }

    fun describe(): String {
        val (loop, own) = runs.partition { isLoop(it) }
        val shown = if (kind == Kind.LoopHeld) loop else own
        return buildString {
            val what =
                when (kind) {
                    Kind.Leaked -> "${shown.size} out after ${waited.inWholeMilliseconds} ms"
                    Kind.LateGiveBack -> "${shown.size} out when its test ended, all back after ${waited.inWholeMilliseconds} ms"
                    Kind.LoopHeld -> "${shown.size} out, held by a loop and not by the connection"
                }
            val ended = if (entry.sawEnd) "ended" else "no end seen: never closed, or its end is not observable here"
            val test = entry.scope.substringAfterLast('/')
            append("${entry.name} ($ended, $test): $what, its config was ${age.inWholeMilliseconds} ms old when the test ended, ")
            append("taken at ${sites(shown)}")
            shown.firstOrNull()?.handles?.firstOrNull()?.origin?.let { o ->
                if (o is Origin.Stack) append("\n").append(o.frames.take(8).joinToString("\n") { "      at $it" })
            }
        }
    }

    private fun sites(runs: List<OutRun>): String =
        runs
            .groupingBy { siteOf(it) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(4)
            .joinToString("; ") { (site, n) -> "$site x$n" }
}

internal fun frameOf(run: OutRun): List<String> = (run.handles.firstOrNull()?.origin as? Origin.Stack)?.frames.orEmpty()

internal fun siteOf(run: OutRun): String {
    val frames = frameOf(run)
    val ours = frames.firstOrNull { it.startsWith("com.ditchoom.") } ?: frames.firstOrNull() ?: return "(not recorded)"
    return Regex("""\(([^)]*)\)""").find(ours)?.groupValues?.get(1) ?: ours
}

private val loopFrame = Regex("""\.loop\.|Loop[A-Z]|Loop\.""")

/**
 * Memory a loop took for its own life is the loop's, not a connection's: it is named, and does not fail a test. Who asked decides:
 * the code that took the buffer is the first frame of ours on the stack. A loop's own set-up asks from a loop class; a connection
 * asks from its own code, also when a loop's turn is what ran it (every frame below is the loop, and says nothing about who wanted
 * the memory). What a connection took and nobody gave back is a finding.
 */
internal fun isLoop(run: OutRun): Boolean = askedByLoop(frameOf(run))

/** A frame that only turns a request into a factory call (the buffer library, a module's `FactoryMemory` helpers): not who wanted the memory. */
private fun isAllocationHelper(frame: String): Boolean =
    frame.startsWith("com.ditchoom.buffer.") ||
        frame.substringBefore('(').contains("FactoryMemoryKt.")

internal fun askedByLoop(frames: List<String>): Boolean {
    val asker = frames.firstOrNull { it.startsWith("com.ditchoom.") && !isAllocationHelper(it) } ?: return false
    return loopFrame.containsMatchIn(asker.substringBefore('('))
}

internal fun kindOfCaller(): String {
    val frames = Throwable().stackTraceToString().lineSequence().map { it.trim().removePrefix("at ") }
    val ours = frames.firstOrNull { it.startsWith("com.ditchoom.") && !it.startsWith("com.ditchoom.leakkit.") } ?: return "conn"
    return when (val module = ours.removePrefix("com.ditchoom.").substringBefore('.')) {
        "http" -> "http"
        "socket", "transport", "testkit" -> "socket"
        else -> module
    }
}

/** What settling one scope found: [checked] factories, [stillOut] runs they hold, and a finding for each that held anything at the end. */
class Settled internal constructor(
    val checked: Int,
    val stillOut: Int,
    val findings: List<LeakFinding>,
)

/**
 * The tracked factories of the tests that are not settled yet, with the test each was made in. A factory remembers buffers it made,
 * each with the stack that took it, also ones given back: so [settle] hands a scope's factories out of the registry for good, and
 * what the registry keeps is bounded by the running test and the classes around it, not by the tests the process has run.
 */
object LeakRegistry {
    private val all = AtomicReference<List<LeakEntry>>(emptyList())
    private val counts = AtomicReference<Map<String, Int>>(emptyMap())

    /** The test (or class) that is running: set by the JUnit listener; what an entry made now belongs to. */
    @kotlin.concurrent.Volatile
    var scope: String = "(outside a test)"

    internal fun open(
        kind: String,
        delegate: com.ditchoom.buffer.BufferFactory,
    ): LeakEntry {
        var n: Int
        while (true) {
            val seen = counts.load()
            n = (seen[kind] ?: 0) + 1
            if (counts.compareAndSet(seen, seen + (kind to n))) break
        }
        val entry = LeakEntry("$kind#$n", scope, delegate.tracked(Capture.Site))
        while (true) {
            val seen = all.load()
            if (all.compareAndSet(seen, seen + entry)) break
        }
        return entry
    }

    /** How many factories the registry holds now, of every scope not settled. */
    val kept: Int get() = all.load().size

    fun entriesOf(scope: String): List<LeakEntry> = all.load().filter { it.scope == scope }

    /** Takes the entries of [scope] out of the registry. */
    private fun take(scope: String): List<LeakEntry> {
        while (true) {
            val seen = all.load()
            val (taken, kept) = seen.partition { it.scope == scope }
            if (taken.isEmpty() || all.compareAndSet(seen, kept)) return taken
        }
    }

    /**
     * The test or class [scope] is over: forgets its entries and waits, until [until] in real time and woken by each give-back (never
     * a sleep), for what they still hold. One moment for all of them: what each holds comes back while another is waited for. Answers one finding per entry that held anything when the scope ended.
     */
    suspend fun settle(
        scope: String,
        until: TimeMark,
    ): Settled {
        val findings = ArrayList<LeakFinding>()
        val ended = take(scope)
        for (entry in ended) {
            val atEnd = entry.factory.outstanding().runs
            if (atEnd.isEmpty()) continue
            val age = entry.age
            val began = TimeSource.Monotonic.markNow()
            val after = entry.factory.awaitReturned((-until.elapsedNow()).coerceAtLeast(Duration.ZERO)).runs
            val waited = began.elapsedNow()
            val loop = atEnd.filter { isLoop(it) }
            when {
                after.any { !isLoop(it) } -> findings += LeakFinding(entry, LeakFinding.Kind.Leaked, after, waited, age)
                atEnd.any { !isLoop(it) } -> findings += LeakFinding(entry, LeakFinding.Kind.LateGiveBack, atEnd, waited, age)
            }
            if (loop.isNotEmpty() && after.any { isLoop(it) }) findings += LeakFinding(entry, LeakFinding.Kind.LoopHeld, after, waited, age)
        }
        // With what the test's own leftovers opened while it was settled: counted, and forgotten too.
        val all = ended + take(scope)
        return Settled(
            all.size,
            all.sumOf {
                it.factory
                    .outstanding()
                    .runs.size
            },
            findings,
        )
    }
}
