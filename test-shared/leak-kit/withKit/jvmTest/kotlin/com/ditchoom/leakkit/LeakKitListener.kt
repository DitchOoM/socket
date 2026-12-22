package com.ditchoom.leakkit

import com.ditchoom.buffer.testkit.sharedPoolOut
import kotlinx.coroutines.runBlocking
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the leak kit over every test of a JVM test task: each test (and class, for what a class-level fixture opens) is settled
 * when it ends, by waiting for its tracked factories to be given back, woken by each give-back and bounded only by a guard far
 * above any machine's speed. On only where the build gave the task `leakkit.dir` (the `jvmTest` tasks, with the kit on).
 *
 * The verdict, which the module's `leakKitVerdict` task enforces:
 *  - LEAK: a factory whose connection ended still holds buffers after the guard. Fails the lane.
 *  - HELD: the same, for a factory whose end was not seen (never closed, or not observable here). Fails the lane.
 *  - LATE: buffers held when the test ended, all given back later. Reported.
 *  - UNSEEN: the shared pool grew by more than the tracked factories hold (code that took `BufferPool.io`, not the injected
 *    factory). Reported.
 *  - LOOP: memory a loop took for its own life. Reported.
 *
 * Each test process writes its own pair of files in the directory, `report-<pid>.txt` and `violations-<pid>.txt`, one line at a
 * time as it goes (so a red test, a hang, a crash or a job limit leaves what happened so far), each bounded: past its limit a
 * file takes no more lines and the count of the dropped ones goes into the TOTAL line. The verdict task merges the files.
 *
 * Tests run one after another in a JVM here, so "the running test" is one value.
 */
class LeakKitListener : TestExecutionListener {
    private val dir = System.getProperty("leakkit.dir")?.let(::File)
    private val enabled = dir != null
    private val pid = ProcessHandle.current().pid()
    private val report = dir?.let { BoundedLines(File(it, "report-$pid.txt"), REPORT_LIMIT) }
    private val violations = dir?.let { BoundedLines(File(it, "violations-$pid.txt"), VIOLATIONS_LIMIT) }
    private val running = ArrayDeque<String>()
    private val poolBefore = HashMap<String, Int>()
    private val keptBefore = HashMap<String, Map<String, Int>>()
    private val poolShapeBefore = HashMap<String, com.ditchoom.buffer.testkit.SharedPoolRuns>()
    private val guard = (System.getProperty("leakkit.guard.seconds")?.toLongOrNull() ?: 60L).seconds
    private val checked = AtomicInteger()
    private val leaked = AtomicInteger()
    private val late = AtomicInteger()
    private val held = AtomicInteger()

    override fun testPlanExecutionStarted(testPlan: org.junit.platform.launcher.TestPlan) {
        if (!enabled) return
        dir?.mkdirs()
        LeakKitHooks.active = JvmLeakHook
        report?.add("LEAKKIT pid $pid listening, guard $guard")
    }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (!enabled) return
        running.addLast(testIdentifier.uniqueId)
        LeakRegistry.scope = testIdentifier.uniqueId
        poolShapeBefore[testIdentifier.uniqueId] = sharedPoolOut()
        poolBefore[testIdentifier.uniqueId] = sharedPoolOut().classes.sumOf { it.out }
        keptBefore[testIdentifier.uniqueId] = LeakKitHooks.keptOnPurpose?.invoke().orEmpty()
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (enabled && testIdentifier.isTest) {
            LeakKitHooks.fixturesGiveBack?.let { giveBack ->
                try {
                    giveBack()
                } catch (_: Throwable) {
                }
            }
        }
        if (!enabled) return
        val id = testIdentifier.uniqueId
        val settled = runBlocking { LeakRegistry.settle(id, guard) }
        checked.addAndGet(settled.checked)
        val name = id.substringAfterLast("/")
        for (f in settled.findings) {
            when (f.kind) {
                LeakFinding.Kind.Leaked -> {
                    val verdict = if (f.entry.sawEnd) "LEAK" else "HELD"
                    (if (f.entry.sawEnd) leaked else held).incrementAndGet()
                    violations?.add("$verdict $name: ${f.describe()}")
                    report?.add("$verdict $name: ${f.describe()}")
                    LeakVerdicts.named?.invoke(id, "$verdict $name: ${f.describe()}")
                }
                LeakFinding.Kind.LateGiveBack -> {
                    late.incrementAndGet()
                    report?.add("LATE $name: ${f.describe()}")
                }
                LeakFinding.Kind.LoopHeld -> report?.add("LOOP $name: ${f.describe()}")
            }
        }
        if (testIdentifier.isTest) {
            val tracked = settled.stillOut
            // A connection's pump gives its runs back as it ends, in the background: a run still out is waited for (bounded by the
            // guard, as a tracked factory's is) before it is called unseen, so the line is a run nobody gave back, not one in flight.
            val before = poolBefore[id] ?: 0
            val deadline = System.nanoTime() + guard.inWholeNanoseconds
            var grew = sharedPoolOut().classes.sumOf { it.out } - before
            // What a reserve held when the test began is in `before`; only what it gained since is this test's.
            val kept = {
                val was = keptBefore[id].orEmpty()
                LeakKitHooks.keptOnPurpose
                    ?.invoke()
                    .orEmpty()
                    .mapValues { (key, now) -> (now - (was[key] ?: 0)).coerceAtLeast(0) }
            }
            while (grew - tracked - kept().values.sum() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(SETTLE_POLL_MILLIS)
                grew = sharedPoolOut().classes.sumOf { it.out } - before
            }
            val named = kept()
            val namedRuns = named.values.sum()
            if (namedRuns > 0) {
                report?.add(
                    "KEPT $name: " + named.entries.filter { it.value > 0 }.joinToString("; ") { "${it.value} run(s) in the ${it.key}" },
                )
            }
            if (grew - tracked - namedRuns > 0) {
                report?.add(
                    "UNSEEN $name: the shared pool grew by $grew run(s), tracked factories hold $tracked and the libraries' named reserves " +
                        "$namedRuns: ${grew - tracked - namedRuns} taken outside an injected factory (or held by a shared loop); " +
                        "by size class: ${grownText(id)}; threads alive: ${Thread.getAllStackTraces().keys.count { it.isAlive }}",
                )
            }
        }
        poolBefore.remove(id)
        keptBefore.remove(id)
        poolShapeBefore.remove(id)
        running.removeLastOrNull()
        LeakRegistry.scope = running.lastOrNull() ?: "(outside a test)"
    }

    private fun grownText(id: String): String {
        val before = poolShapeBefore[id] ?: return "?"
        return sharedPoolOut().grownSince(before).toString()
    }

    override fun testPlanExecutionFinished(testPlan: org.junit.platform.launcher.TestPlan) {
        if (!enabled) return
        LeakKitHooks.active = null
        report?.add(
            "TOTAL pid $pid factories checked=${checked.get()} leaked=${leaked.get()} held=${held.get()} lateGiveBack=${late.get()}" +
                " dropped(report=${report.dropped}, violations=${violations?.dropped})",
        )
    }

    private companion object {
        const val SETTLE_POLL_MILLIS = 10L
        const val REPORT_LIMIT = 8L * 1024 * 1024
        const val VIOLATIONS_LIMIT = 1L * 1024 * 1024
    }
}

/** Lines appended to a file one at a time, each on disk when [add] returns, up to [limit] bytes; later lines are only counted. */
internal class BoundedLines(
    private val file: File,
    private val limit: Long,
) {
    private val written = AtomicLong(0)
    private val droppedLines = AtomicLong(0)

    val dropped: Long get() = droppedLines.get()

    @Synchronized
    fun add(line: String) {
        val bytes = line.length + 1L
        if (written.get() + bytes > limit) {
            droppedLines.incrementAndGet()
            return
        }
        written.addAndGet(bytes)
        file.appendText(line + "\n")
    }
}
