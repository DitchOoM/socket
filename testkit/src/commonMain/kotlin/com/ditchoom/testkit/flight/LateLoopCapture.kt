@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.StuckLoop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the first late loop of a test leaves behind: every thread's stack taken at once (monitors and synchronizers
 * included where the platform lists them), the late loop's native stack where the platform gives one without privilege,
 * and the machine's state. Each part is bounded by [LATE_LOOP_PART_BYTES]. [at] is the wall-clock time it was taken.
 */
internal sealed interface LateStacks {
    class Taken(
        val at: String,
        val threads: String,
        val native: NativeStack,
        val machine: String,
    ) : LateStacks

    class Unavailable(
        val reason: String,
    ) : LateStacks
}

/** The late loop thread's native stack: where the OS lets a process read its own without privilege. */
internal sealed interface NativeStack {
    class Taken(
        val tool: String,
        val text: String,
    ) : NativeStack

    class Unavailable(
        val reason: String,
    ) : NativeStack
}

/** The most bytes of text one part of a capture keeps. */
internal const val LATE_LOOP_PART_BYTES = 512 * 1024

/**
 * Takes the stacks of every thread, the native stack of [late]'s loop thread, and the machine's load, now. Called from a
 * thread of the capture's own, never the loop's: a loop that is stuck cannot be asked.
 */
internal expect fun takeLateStacks(late: LateLoop): LateStacks

/**
 * Starts, once per process, the thread that looks at every running loop's gauge ([LateLoops.running]) and calls [report]
 * for one whose pass has run past [LateLoops.BOUND] on its own clock while it still runs, where the platform has threads.
 */
internal expect fun startLateLoopWatch(report: LateLoopSink)

/**
 * The first late loop of a test, written beside its flight recording: `<method>.late.txt` (the fact, the time, the machine's
 * state), `<method>.late.threads.txt` and `<method>.late.native.txt`, under the test's directory in the flight directory,
 * where every CI lane's upload finds them. A loop reports itself ([LateLoops.report]) when a deadline ran late or a pass ran
 * long, and a watch thread reports one whose pass still runs past the bound: the first of either, once per test, takes the
 * capture. Nothing is taken, and nothing but one atomic read is paid, unless a loop is late.
 */
internal object LateLoopCapture {
    private val current = AtomicReference<TestName?>(null)
    private val claimed = AtomicInt(1)
    private val taken = MutableStateFlow(0)
    private val installed = AtomicInt(0)

    /** Captures taken by this process, for a test that proves there was exactly one, or none. */
    val captures: Int get() = taken.value

    /** Suspends until this process has taken [count] captures: the capture is written before it is counted, so a count seen is a capture on disk. */
    suspend fun awaitCaptures(count: Int) {
        taken.first { it >= count }
    }

    /** The path of the last capture's summary file, or empty. */
    private val last = AtomicReference("")

    fun lastSummary(): String = last.load()

    /** A test begins under [test]: its first late loop will be captured. */
    fun begin(test: TestName?) {
        current.store(test)
        claimed.store(0)
        if (installed.compareAndSet(0, 1)) {
            val sink =
                object : LateLoopSink {
                    override fun late(report: LateLoop) = this@LateLoopCapture.late(report)

                    override fun stuck(report: StuckLoop) = this@LateLoopCapture.stuck(report)
                }
            LateLoops.listen(sink)
            startLateLoopWatch(sink)
        }
    }

    /** The test is over: a loop that is late now is not its. */
    fun end() {
        claimed.store(1)
        current.store(null)
    }

    /** Any thread: [report] says a loop is late. */
    fun late(report: LateLoop) {
        if (claimed.load() != 0 || !claimed.compareAndSet(0, 1)) return
        val test = current.load() ?: TestName("unnamed", "late-loop")
        val written = write(test, report, takeLateStacks(report))
        taken.update { it + 1 }
        last.store(written)
        println("core-flight: ${test.testClass}.${test.method} had a late loop ($report); evidence: $written")
    }

    /** Any thread but the loop's: [report] says a loop that an observer listens to is stuck. Its steps are kept beside the late loop's capture. */
    fun stuck(report: StuckLoop) {
        val test = current.load() ?: return
        val directory = flightDirectory() + "/" + test.testClass
        if (makeDirectories(directory)) writeTextFile("$directory/${test.method}.stuck.txt", "$report\n")
    }

    /** What the loops named [loop] did last: one line of numbers a step. */
    private fun stepsOf(loop: String): String =
        LateLoops.running().filter { it.name == loop }.joinToString("") { "last steps of $loop:\n${it.lastSteps()}\n" }

    private fun write(
        test: TestName,
        report: LateLoop,
        stacks: LateStacks,
    ): String {
        val directory = flightDirectory() + "/" + test.testClass
        if (!makeDirectories(directory)) return "unwritable: $directory"
        val stem = "$directory/${test.method}.late"
        val summary = StringBuilder()
        summary.append("late loop: ").append(report).append('\n')
        summary.append("loop thread: ").append(report.loop).append('\n')
        summary.append(stepsOf(report.loop))
        when (stacks) {
            is LateStacks.Taken -> {
                summary.append("taken at: ").append(stacks.at).append('\n')
                summary.append(stacks.machine)
                writeTextFile("$stem.threads.txt", header(report, stacks.at) + stacks.threads)
                when (val native = stacks.native) {
                    is NativeStack.Taken ->
                        writeTextFile(
                            "$stem.native.txt",
                            header(report, stacks.at) + "tool: ${native.tool}\n" + native.text,
                        )
                    is NativeStack.Unavailable -> summary.append("native stack: unavailable: ").append(native.reason).append('\n')
                }
            }
            is LateStacks.Unavailable -> summary.append("stacks: unavailable: ").append(stacks.reason).append('\n')
        }
        writeTextFile("$stem.txt", summary.toString())
        return "$stem.txt"
    }

    private fun header(
        report: LateLoop,
        at: String,
    ) = "late loop $report\ntaken at $at; the late loop's thread is named ${report.loop}\n\n"
}
