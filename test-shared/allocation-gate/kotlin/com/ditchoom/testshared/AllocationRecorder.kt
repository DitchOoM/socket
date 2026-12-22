package com.ditchoom.testshared

import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordingFile
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * What an allocation gate does after it failed. The verdict is the first measurement's and is never touched. The test runner's failure
 * listener (testkit, by reflection, so no module needs to know this file) calls [explain] with a repeat of the failed test; the repeat runs
 * as often as sampling needs, in the same process, under a Flight Recorder allocation recording, and [AllocationWindows] tells this object
 * when each measured window opens and closes (only while [recording]; one static read otherwise). The answer keeps only the samples that fell
 * inside a measured window on its thread: class, estimated bytes per window, call site. Nothing here runs unless a gate failed.
 */
object AllocationRecorder {
    /** True only while [explain] repeats a failed gate. */
    @JvmField
    @Volatile
    var recording: Boolean = false

    private class Window(
        val thread: Long,
        val from: Instant,
        val to: Instant,
    )

    private val opened = ConcurrentHashMap<Long, Instant>()
    private val counted = AtomicLong()
    private val windows = ConcurrentLinkedQueue<Window>()

    @JvmStatic
    fun windowOpens(thread: Long) {
        opened[thread] = Instant.now()
    }

    @JvmStatic
    fun windowCloses(
        thread: Long,
        bytes: Long,
    ) {
        val from = opened.remove(thread) ?: return
        windows += Window(thread, from, Instant.now())
        counted.addAndGet(bytes)
    }

    private const val BUDGET_NANOS = 3_000_000_000L
    private const val MAX_REPEATS = 400
    private const val ENOUGH_WINDOWS = 4_000
    private const val TOP = 8
    private val JDK_PACKAGES = listOf("java.", "jdk.")

    /** Repeats [again] (the failed test, its own failure swallowed) as often as sampling needs; answers the explanation text. */
    @JvmStatic
    fun explain(again: Runnable): String {
        val file = Files.createTempFile("alloc-explain", ".jfr")
        try {
            windows.clear()
            counted.set(0)
            opened.clear()
            var repeats = 0
            Recording().use { recording ->
                recording.enable("jdk.ObjectAllocationSample").with("throttle", "off").withStackTrace()
                recording.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace()
                recording.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace()
                recording.start()
                this.recording = true
                try {
                    val start = System.nanoTime()
                    while (repeats < MAX_REPEATS && windows.size < ENOUGH_WINDOWS && System.nanoTime() - start < BUDGET_NANOS) {
                        again.run()
                        repeats++
                    }
                } finally {
                    this.recording = false
                }
                recording.stop()
                recording.dump(file)
            }
            val inWindows = windows.toList()
            if (inWindows.isEmpty()) return "ALLOCATION EXPLAINED: the repeat of the test measured no window; the verdict above stands"
            val byThread = inWindows.groupBy { it.thread }
            val sites = HashMap<String, Long>()
            RecordingFile(file).use { events ->
                while (events.hasMoreEvents()) {
                    val event = events.readEvent()
                    val thread = event.thread?.javaThreadId ?: continue
                    val mine = byThread[thread] ?: continue
                    val at = event.startTime
                    if (mine.none { !at.isBefore(it.from) && !at.isAfter(it.to) }) continue
                    val cls = event.getClass("objectClass")?.name ?: continue
                    val frames = event.stackTrace?.frames.orEmpty()
                    val frame =
                        frames.firstOrNull { !inJdk(it.method.type.name) } ?: frames.firstOrNull()
                    val site = frame?.let { "${it.method.type.name}.${it.method.name}:${it.lineNumber}" } ?: "(no stack)"
                    sites.merge("$cls  at $site", weightOf(event), Long::plus)
                }
            }
            val total = sites.values.sum().coerceAtLeast(1)
            val perWindow = counted.get() / inWindows.size
            return buildString {
                appendLine(
                    "ALLOCATION EXPLAINED (the verdict above is the first measurement's; this repeats the test $repeats times under an " +
                        "allocation recording and keeps ${inWindows.size} measured windows of $perWindow B each on average):",
                )
                if (sites.isEmpty()) {
                    appendLine("  no allocation sample fell inside a window: the body allocates too little to be sampled")
                }
                sites.entries
                    .sortedByDescending { it.value }
                    .take(TOP)
                    .forEach { (what, weight) ->
                        // Samples are weighted by buffer size, so only their SHARE is trusted; the bytes are the windows' own count.
                        appendLine("  ${100 * weight / total}% (~${perWindow * weight / total} B per window)  $what")
                    }
            }
        } catch (e: Throwable) {
            return "ALLOCATION EXPLAINED: the recorder failed (${e.javaClass.simpleName}: ${e.message}); the verdict above stands"
        } finally {
            recording = false
            Files.deleteIfExists(file)
        }
    }

    private fun inJdk(typeName: String): Boolean = JDK_PACKAGES.any { typeName.startsWith(it) }

    private fun weightOf(event: RecordedEvent): Long =
        when {
            event.eventType.name == "jdk.ObjectAllocationSample" -> event.getLong("weight")
            event.hasField("allocationSize") -> event.getLong("allocationSize")
            else -> 0L
        }
}
