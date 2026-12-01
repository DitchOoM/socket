package com.ditchoom.socket.quic.core.observe

import android.os.Build
import android.os.Trace

/**
 * How this runtime writes system-trace sections, chosen once. `Trace.isEnabled()` needs API 29; below it the system's
 * own check inside `beginSection` is the gate, which is one read of a flag too. A JVM running Android unit tests
 * against the stub `android.jar` has no system trace: its stub throws, or does nothing.
 */
private enum class SystemTracing { WhenRecording, ByBeginSection, Absent }

private val tracing: SystemTracing =
    try {
        if (Build.VERSION.SDK_INT >= 29) {
            Trace.isEnabled()
            SystemTracing.WhenRecording
        } else {
            Trace.beginSection(PROBE_LABEL)
            Trace.endSection()
            SystemTracing.ByBeginSection
        }
    } catch (stub: RuntimeException) {
        SystemTracing.Absent
    }

/** The one empty section the API 28 choice writes, when a trace is recording. */
private const val PROBE_LABEL = "quic.trace.probe"

internal actual fun traceBegin(section: TraceSection): TraceMark =
    when (tracing) {
        SystemTracing.WhenRecording -> if (Trace.isEnabled()) opened(section) else TraceMark.Skipped
        SystemTracing.ByBeginSection -> opened(section)
        SystemTracing.Absent -> TraceMark.Skipped
    }

private fun opened(section: TraceSection): TraceMark {
    Trace.beginSection(section.label)
    return TraceMark.Opened
}

internal actual fun traceEnd(mark: TraceMark) =
    when (mark) {
        TraceMark.Opened -> Trace.endSection()
        TraceMark.Skipped -> Unit
    }
