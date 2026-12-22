@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopWaitedOn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.milliseconds

/** Every thread's stack with the monitors and synchronizers each holds, or null where the platform does not list them. */
internal expect fun threadsWithLocks(): String?

/** This process's id, or null where it is not known. */
internal expect fun ownPid(): Long?

/** The machine's load, as text, where the platform reports it. */
internal expect fun machineLoad(): String

/** How often the watch looks at the loops' gauges. A look is a handful of atomic reads. */
private val WATCH_EVERY = 100.milliseconds

/** `sample` holds its process this long on macOS; the stall is already a second old, and one second names the stack. */
private const val SAMPLE_SECONDS = 1

/** What the tool that reads another thread's stack may take before it is stopped. */
private const val NATIVE_TOOL_SECONDS = 20L

/** How many times the watch has looked at the gauges: a test that proves nothing was taken awaits looks, not time. */
internal val lateLoopWatchLooks = MutableStateFlow(0L)

internal actual fun startLateLoopWatch(report: LateLoopSink) {
    Thread({
        while (true) {
            LockSupport.parkNanos(WATCH_EVERY.inWholeNanoseconds)
            lateLoopWatchLooks.update { it + 1 }
            for (gauge in LateLoops.running()) {
                val ran = gauge.passRunningFor()
                // On the loop's own clock: a pass still running past the bound is a loop that is held right now.
                if (ran.inWholeNanoseconds > LateLoops.BOUND_NANOS) {
                    report.late(LateLoop(gauge.name, ran, LateLoops.BOUND, LoopWaitedOn.Pass, gauge.passes()))
                }
            }
        }
    }, "core-flight-late-loop-watch").apply { isDaemon = true }.start()
}

internal actual fun takeLateStacks(late: LateLoop): LateStacks {
    // A loop that reports itself has finished the stall: its stack shows the report, not the culprit, and sampling it would
    // wait for another process on the loop's own thread. Only the watch, which sees a pass still running, takes stacks.
    if (Thread.currentThread().name.startsWith(late.loop)) {
        return LateStacks.Unavailable(
            "the loop reported itself after its stall had ended; only the watch takes a stack, while a pass is held",
        )
    }
    val at =
        java.time.Instant
            .now()
            .toString()
    val machine =
        StringBuilder()
            .append("machine: ")
            .append(machineLoad())
            .append('\n')
            .toString()
    val threads = cut(threadsWithLocks() ?: plainThreads(), late.loop)
    return LateStacks.Taken(at, threads, nativeStackOf(late.loop), machine)
}

/** [text] within [LATE_LOOP_PART_BYTES], the late loop's own block first when [loop] names one. */
private fun cut(
    text: String,
    loop: String,
): String {
    val blocks = text.split("\n\n")
    val own = blocks.filter { it.startsWith("\"$loop\"") }
    val ordered = (own + (blocks - own.toSet())).joinToString("\n\n")
    return if (ordered.length <= LATE_LOOP_PART_BYTES) {
        ordered
    } else {
        ordered.substring(0, LATE_LOOP_PART_BYTES) + "\n[cut at $LATE_LOOP_PART_BYTES characters]\n"
    }
}

private fun plainThreads(): String {
    val text = StringBuilder()
    for ((thread, frames) in Thread.getAllStackTraces()) {
        text
            .append('"')
            .append(thread.name)
            .append("\" tid=")
            .append(thread.id)
            .append(' ')
            .append(thread.state)
            .append('\n')
        for (frame in frames) text.append("    at ").append(frame).append('\n')
        text.append('\n')
    }
    return text.toString()
}

private fun nativeStackOf(loop: String): NativeStack {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in os -> macSample()
        "linux" in os -> procfsStacks(loop)
        else -> NativeStack.Unavailable("no native stack without privilege on $os")
    }
}

/** `sample <pid> 1`: macOS reads a same-user process's native stacks without root. It holds the process for [SAMPLE_SECONDS] s. */
private fun macSample(): NativeStack {
    val pid = ownPid() ?: return NativeStack.Unavailable("process id unknown")
    val out = File.createTempFile("late-loop-sample", ".txt")
    val said = File.createTempFile("late-loop-sample", ".log")
    try {
        val process =
            try {
                ProcessBuilder("sample", pid.toString(), SAMPLE_SECONDS.toString(), "-file", out.path)
                    .redirectErrorStream(true)
                    .redirectOutput(said)
                    .start()
            } catch (e: java.io.IOException) {
                return NativeStack.Unavailable("sample did not start: ${e.message}")
            }
        if (!process.waitFor(NATIVE_TOOL_SECONDS, TimeUnit.SECONDS)) {
            // The one process this capture started, by its handle.
            process.destroyForcibly()
            return NativeStack.Unavailable("sample ran past $NATIVE_TOOL_SECONDS s and was stopped")
        }
        val text = out.readText()
        return NativeStack.Taken("sample $pid $SAMPLE_SECONDS", boundedText(text))
    } finally {
        out.delete()
        said.delete()
    }
}

/**
 * Linux gives a process's own threads' kernel state without privilege: each thread's name, state, the kernel function it
 * waits in (`wchan`) and the system call it is in. Not a call stack: that needs ptrace or root, which a test does not take.
 */
private fun procfsStacks(loop: String): NativeStack {
    val tasks = File("/proc/self/task").listFiles() ?: return NativeStack.Unavailable("/proc/self/task is not readable")
    val text = StringBuilder()
    val comm = loop.take(COMM_LENGTH)
    for (task in tasks.sortedBy { it.name.toLongOrNull() ?: 0L }) {
        val name = read(task, "comm").trim()
        val own = name == comm
        text
            .append(
                if (own) "* " else "  ",
            ).append(task.name)
            .append(' ')
            .append(name)
            .append(" state=")
            .append(stateOf(read(task, "stat")))
        text.append(" wchan=").append(read(task, "wchan").trim().ifEmpty { "0" })
        if (own) text.append(" syscall=").append(read(task, "syscall").trim().ifEmpty { "-" })
        text.append('\n')
    }
    return NativeStack.Taken("/proc/self/task (kernel state; a call stack needs privilege)", boundedText(text.toString()))
}

/** The state letter of a `stat` line: after the parenthesised command name. */
private fun stateOf(stat: String): String = stat.substringAfterLast(") ", "?").take(1)

private fun read(
    task: File,
    name: String,
): String =
    try {
        File(task, name).readText()
    } catch (e: java.io.IOException) {
        ""
    }

private const val COMM_LENGTH = 15

private fun boundedText(text: String): String =
    if (text.length <=
        LATE_LOOP_PART_BYTES
    ) {
        text
    } else {
        text.substring(0, LATE_LOOP_PART_BYTES) + "\n[cut at $LATE_LOOP_PART_BYTES characters]\n"
    }
