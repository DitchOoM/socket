package com.ditchoom.testkit.flight

import androidx.test.platform.app.InstrumentationRegistry

/** Where an Android test's flight recordings go. */
private sealed interface FlightSink {
    /** A host-side unit test, handed `core.flight.dir`: files under [directory], named relative to the repository root. */
    class HostFiles(
        val directory: String,
    ) : FlightSink

    /**
     * An instrumented test: files under `core-flight/` in [pulled], the instrumentation's additional test output
     * directory, which the Android Gradle plugin makes on the device before the run and pulls to the module's
     * `build/outputs/connected_android_test_additional_output/` after it, before it uninstalls the test app. Named
     * relative to [pulled], so a manifest line reads `core-flight/<TestClass>/<file>`.
     */
    class PulledFiles(
        val pulled: String,
    ) : FlightSink {
        val directory: String get() = "$pulled/$FLIGHT_DIRECTORY"
    }

    /** No directory this process writes reaches the host, for [reason]: nothing is written. */
    class Unwritable(
        val reason: String,
    ) : FlightSink
}

private val sink: FlightSink = sinkOfThisProcess()

/**
 * `core.flight.dir` for a host-side test, else the instrumentation's additional test output directory. The registry is
 * a `compileOnly` dependency, absent outside an instrumented run, and throws before the runner registered its arguments.
 */
private fun sinkOfThisProcess(): FlightSink {
    val host = System.getProperty("core.flight.dir").orEmpty()
    if (host.isNotEmpty()) return FlightSink.HostFiles(host)
    val pulled = runCatching { InstrumentationRegistry.getArguments().getString(ADDITIONAL_TEST_OUTPUT) }.getOrNull().orEmpty()
    if (pulled.isNotEmpty()) return FlightSink.PulledFiles(pulled)
    return FlightSink.Unwritable("neither core.flight.dir nor the $ADDITIONAL_TEST_OUTPUT instrumentation argument is set")
}

internal actual fun flightDirectory(): String =
    when (val at = sink) {
        is FlightSink.HostFiles -> at.directory
        is FlightSink.PulledFiles -> at.directory
        is FlightSink.Unwritable -> "(no flight directory: ${at.reason})"
    }

internal actual fun makeDirectories(path: String): Boolean =
    when (sink) {
        is FlightSink.HostFiles, is FlightSink.PulledFiles -> jvmMakeDirectories(path)
        is FlightSink.Unwritable -> false
    }

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean =
    when (sink) {
        is FlightSink.HostFiles, is FlightSink.PulledFiles -> jvmWriteTextFile(path, text)
        is FlightSink.Unwritable -> false
    }

internal actual fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean =
    when (sink) {
        is FlightSink.HostFiles, is FlightSink.PulledFiles -> jvmWriteBytesFile(path, bytes)
        is FlightSink.Unwritable -> false
    }

internal actual fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer = jvmReadBytesFile(path, memory)

/** Through `java.io`: the test apps run on API levels without `java.nio.file.Path.of`. */
internal actual fun appendText(
    path: String,
    text: String,
): Boolean =
    when (sink) {
        is FlightSink.HostFiles, is FlightSink.PulledFiles ->
            try {
                java.io.FileWriter(path, true).use { it.write(text) }
                true
            } catch (failed: java.io.IOException) {
                false
            }
        is FlightSink.Unwritable -> false
    }

internal actual fun repoRelative(path: String): String =
    when (val at = sink) {
        is FlightSink.HostFiles -> jvmRepoRelative(path)
        is FlightSink.PulledFiles -> path.removePrefix("${at.pulled}/")
        is FlightSink.Unwritable -> path
    }

internal actual fun flightLane(): String = jvmFlightLane()

internal actual fun platformTraces(): PlatformTraces =
    when (sink) {
        is FlightSink.HostFiles, is FlightSink.PulledFiles -> jvmPlatformTraces()
        is FlightSink.Unwritable -> PlatformTraces.None
    }

internal actual fun isTestAbort(failure: Throwable): Boolean = jvmIsTestAbort(failure)

internal actual fun testNameOf(site: Throwable): SiteName = jvmTestNameOf(site)

private const val ADDITIONAL_TEST_OUTPUT = "additionalTestOutputDir"
private const val FLIGHT_DIRECTORY = "core-flight"

/** How many failed or stalled tests per process leave a heap dump: each is tens of megabytes and pauses the process to write. */
private const val HEAP_DUMPS = 3

private val heapDumps =
    java.util.concurrent.atomic
        .AtomicInteger()

/** On a device, the first [HEAP_DUMPS] failed tests of the process dump the heap into the pulled directory. */
internal actual fun dumpHeap(
    stem: String,
    directory: String,
): HeapDump =
    when (val at = sink) {
        is FlightSink.HostFiles -> HeapDump.NotTaken("a host-side test leaves no heap dump")
        is FlightSink.Unwritable -> HeapDump.NotTaken(at.reason)
        is FlightSink.PulledFiles ->
            if (heapDumps.getAndIncrement() >= HEAP_DUMPS) {
                HeapDump.NotTaken("this process already dumped its heap for $HEAP_DUMPS failed tests")
            } else {
                val path = "$directory/$stem.hprof"
                try {
                    android.os.Debug.dumpHprofData(path)
                    HeapDump.Written(path)
                } catch (failed: java.io.IOException) {
                    HeapDump.NotTaken("dumpHprofData failed: $failed")
                }
            }
    }

internal actual fun captureHeavyIds(): String = jvmSetting("core.capture.heavy", "CORE_CAPTURE_HEAVY")

internal actual fun newFlightSpill(
    test: TestName,
    directory: String,
): com.ditchoom.trace.FlightSpill? = null

internal actual fun flightLimitBytes(): Long = com.ditchoom.trace.FlightEvidence.DEFAULT_LIMIT_BYTES
