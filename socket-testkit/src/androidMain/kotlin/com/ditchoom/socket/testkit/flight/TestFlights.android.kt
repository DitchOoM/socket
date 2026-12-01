package com.ditchoom.socket.testkit.flight

import android.util.Log

/** Where an Android test's flight recordings go. */
private sealed interface FlightSink {
    /** A host-side unit test, handed `core.flight.dir`: files under [directory]. */
    class Files(
        val directory: String,
    ) : FlightSink

    /**
     * An instrumented test: its app is uninstalled when the run ends, taking any file it wrote, while the run's logcat is
     * kept. Each line is logged under [FLIGHT_TAG] as `<path><TAB><trace line>`, and `scripts/android-core-flight.sh`
     * rebuilds the files from the logcat.
     */
    data object Logcat : FlightSink
}

private val sink: FlightSink = System.getProperty("core.flight.dir")?.let { FlightSink.Files(it) } ?: FlightSink.Logcat

internal actual fun flightDirectory(): String =
    when (val at = sink) {
        is FlightSink.Files -> at.directory
        is FlightSink.Logcat -> FLIGHT_TAG
    }

internal actual fun makeDirectories(path: String): Boolean =
    when (sink) {
        is FlightSink.Files -> jvmMakeDirectories(path)
        is FlightSink.Logcat -> true
    }

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean =
    when (sink) {
        is FlightSink.Files -> jvmWriteTextFile(path, text)
        is FlightSink.Logcat -> logLines(path, text)
    }

internal actual fun isTestAbort(failure: Throwable): Boolean = jvmIsTestAbort(failure)

internal actual fun testNameOf(site: Throwable): SiteName = jvmTestNameOf(site)

private fun logLines(
    path: String,
    text: String,
): Boolean {
    var written = true
    for (line in text.lineSequence()) {
        if (line.isEmpty()) continue
        written = Log.i(FLIGHT_TAG, "$path\t$line") > 0 && written
    }
    return written
}

private const val FLIGHT_TAG = "core-flight"
