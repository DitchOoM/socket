package com.ditchoom.leakkit

import com.ditchoom.buffer.testkit.sharedPoolOut
import kotlinx.coroutines.runBlocking
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the leak kit over every test of a JVM test task: each test (and class, for what a class-level fixture opens) is settled
 * when it ends, by waiting for its tracked factories to be given back, woken by each give-back and bounded only by a guard far
 * above any machine's speed.
 *
 * A factory that still holds buffers after the guard is a leak and goes to the file named by `leakkit.violations`, which the
 * module's jvmTest task reads when the tests are done and fails on. A factory that held buffers when its test ended and gave them
 * back later is written to `leakkit.report` with how long it took; memory a loop holds for its own life is named under the loop.
 * What the shared pool grew by that no tracked factory holds (code that took `BufferPool.io` and not the injected factory) is written
 * to the report as `UNSEEN`.
 *
 * Tests run one after another in a JVM here, so "the running test" is one value.
 */
class LeakKitListener : TestExecutionListener {
    private val reportFile = System.getProperty("leakkit.report")?.let(::File)
    private val violationsFile = System.getProperty("leakkit.violations")?.let(::File)
    private val enabled = reportFile != null
    private val running = ArrayDeque<String>()
    private val poolBefore = HashMap<String, Int>()
    private val guard = (System.getProperty("leakkit.guard.seconds")?.toLongOrNull() ?: 60L).seconds
    private val checked = AtomicInteger()
    private val leaked = AtomicInteger()
    private val late = AtomicInteger()
    private val held = AtomicInteger()

    override fun testPlanExecutionStarted(testPlan: org.junit.platform.launcher.TestPlan) {
        if (enabled) report("LEAKKIT listening, guard $guard")
    }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (!enabled) return
        running.addLast(testIdentifier.uniqueId)
        LeakRegistry.scope = testIdentifier.uniqueId
        poolBefore[testIdentifier.uniqueId] = sharedPoolOut().classes.sumOf { it.out }
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!enabled) return
        val id = testIdentifier.uniqueId
        val findings = runBlocking { LeakRegistry.settle(id, guard) }
        checked.addAndGet(LeakRegistry.entriesOf(id).size)
        val name = id.substringAfterLast("/")
        for (f in findings) {
            when (f.kind) {
                LeakFinding.Kind.Leaked ->
                    if (f.entry.sawEnd) {
                        leaked.incrementAndGet()
                        violationsFile?.appendText("$name: ${f.describe()}\n")
                        report("LEAK $name: ${f.describe()}")
                    } else {
                        held.incrementAndGet()
                        report("HELD $name: ${f.describe()}")
                    }
                LeakFinding.Kind.LateGiveBack -> {
                    late.incrementAndGet()
                    report("LATE $name: ${f.describe()}")
                }
                LeakFinding.Kind.LoopHeld -> report("LOOP $name: ${f.describe()}")
            }
        }
        if (testIdentifier.isTest) {
            val tracked = LeakRegistry.entriesOf(id).sumOf { it.factory.outstanding().runs.size }
            val grew = sharedPoolOut().classes.sumOf { it.out } - (poolBefore[id] ?: 0)
            if (grew - tracked > 0) report("UNSEEN $name: the shared pool grew by $grew run(s), tracked factories hold $tracked: ${grew - tracked} taken outside an injected factory (or held by a shared loop)")
        }
        poolBefore.remove(id)
        running.removeLastOrNull()
        LeakRegistry.scope = running.lastOrNull() ?: "(outside a test)"
    }

    override fun testPlanExecutionFinished(testPlan: org.junit.platform.launcher.TestPlan) {
        if (!enabled) return
        report("TOTAL factories checked=${checked.get()} leaked=${leaked.get()} held=${held.get()} lateGiveBack=${late.get()}")
    }

    private fun report(line: String) {
        reportFile?.appendText(line + "\n")
    }
}
