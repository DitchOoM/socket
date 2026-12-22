package com.ditchoom.testshared

import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordingFile
import java.lang.management.ManagementFactory
import java.nio.file.Files

/**
 * What an allocation gate does after it failed: [AllocationWindows] remembers the body it last measured on this thread, and the test
 * runner's failure listener (testkit, by reflection, so no module needs to know this file) calls [explainLast] when the test failed.
 * The body then runs again, as often as sampling needs, in the same process under a Flight Recorder allocation recording, and the
 * answer names the classes it allocated with their sizes and the call site. The verdict is the first measurement's and is never
 * touched: this only explains it. Nothing here runs unless a gate failed.
 */
object AllocationRecorder {
    private val last = ThreadLocal<() -> Unit>()

    /** A window is about to be measured: [body] is what it runs. */
    @JvmStatic
    fun remember(body: () -> Unit) = last.set(body)

    /** A test begins or passed: nothing is kept for it. */
    @JvmStatic
    fun forget() = last.remove()

    private const val TARGET_BYTES = 128L * 1024 * 1024
    private const val MAX_RUNS = 2_000_000
    private const val BUDGET_NANOS = 4_000_000_000L
    private const val TOP = 8

    /** The text for the failed gate of the calling thread, or null when it measured no body. Called by the listener, by reflection. */
    @JvmStatic
    fun explainLast(): String? {
        val body = last.get() ?: return null
        last.remove()
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val me = Thread.currentThread()
        val file = Files.createTempFile("alloc-explain", ".jfr")
        try {
            var runs = 0
            var bytes = 0L
            Recording().use { recording ->
                // Per-allocation events are not available in a JVM: the sample event with no throttle is the finest, weighted by bytes.
                recording.enable("jdk.ObjectAllocationSample").withThrottle("off").withStackTrace()
                recording.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace()
                recording.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace()
                recording.start()
                val before = threads.getThreadAllocatedBytes(me.id)
                val start = System.nanoTime()
                while (runs < MAX_RUNS && bytes < TARGET_BYTES && System.nanoTime() - start < BUDGET_NANOS) {
                    body()
                    runs++
                    if (runs % 64 == 0) bytes = threads.getThreadAllocatedBytes(me.id) - before
                }
                bytes = threads.getThreadAllocatedBytes(me.id) - before
                recording.stop()
                recording.dump(file)
            }
            if (runs == 0) return null
            val perRun = bytes / runs
            val byClassAndSite = HashMap<String, Long>()
            RecordingFile(file).use { events ->
                while (events.hasMoreEvents()) {
                    val event = events.readEvent()
                    if (event.eventThread?.javaThreadId != me.id) continue
                    val weight = weightOf(event)
                    val cls = event.getClass("objectClass")?.name ?: continue
                    val frame = event.stackTrace?.frames?.firstOrNull { !it.method.type.name.startsWith("java.") && !it.method.type.name.startsWith("jdk.") }
                        ?: event.stackTrace?.frames?.firstOrNull()
                    val site = frame?.let { "${it.method.type.name}.${it.method.name}:${it.lineNumber}" } ?: "(no stack)"
                    byClassAndSite.merge("$cls  at $site", weight, Long::plus)
                }
            }
            val total = byClassAndSite.values.sum().coerceAtLeast(1)
            return buildString {
                appendLine(
                    "ALLOCATION EXPLAINED (the verdict above is the first measurement's; this is a repeat of the same body under a JFR allocation " +
                        "recording): $runs runs, $perRun B per run on this thread (JFR itself adds some).",
                )
                appendLine("Where the bytes went, as an estimate from allocation samples (per run):")
                byClassAndSite.entries
                    .sortedByDescending { it.value }
                    .take(TOP)
                    .forEach { (what, weight) -> appendLine("  ~${perRun * weight / total} B  $what") }
                if (byClassAndSite.isEmpty()) appendLine("  no sample landed on this thread: the body allocates too little to be sampled")
            }
        } catch (e: Throwable) {
            return "ALLOCATION EXPLAINED: the recorder failed (${e.javaClass.simpleName}: ${e.message}); the verdict above stands"
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun weightOf(event: RecordedEvent): Long =
        when {
            event.eventType.name == "jdk.ObjectAllocationSample" -> event.getLong("weight")
            event.hasField("allocationSize") -> event.getLong("allocationSize")
            else -> 0L
        }
}
