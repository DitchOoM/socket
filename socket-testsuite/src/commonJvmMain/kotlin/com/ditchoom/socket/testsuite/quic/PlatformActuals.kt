package com.ditchoom.socket.testsuite.quic

import com.ditchoom.socket.quic.forEach
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

actual fun isAppleKNative(): Boolean = false

// Android: an instrumented test has no host path, so this is null there, and nothing on Android pins the CA.
actual fun readHarnessCaCertPem(path: String): String? =
    java.io
        .File(path)
        .takeIf { it.isFile && it.canRead() }
        ?.readText()
        ?.trim()

// Android: an instrumented test inherits the DEVICE's environment, so this is off there unless a device sets it.
internal actual fun traceRingRequested(): Boolean = System.getenv("QUIC_TEST_TRACE_RING") == "1"

actual fun isKotlinNative(): Boolean = false

actual fun quicHarnessAvailability(): QuicHarnessAvailability = QuicHarnessAvailability.Available

actual fun armStallDump(
    after: Duration,
    label: String,
): StallDump {
    val due = StallDumpTimer.schedule({ println(stallDumpOf(label)) }, after.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    return StallDump { due.cancel(false) }
}

private fun stallDumpOf(label: String): String =
    buildString {
        append("STALL-DUMP ").append(label).append('\n')
        for ((thread, stack) in Thread.getAllStackTraces()) {
            append("\"")
                .append(thread.name)
                .append("\" ")
                .append(thread.state)
                .append('\n')
            stack.forEach { append("    at ").append(it).append('\n') }
        }
    }

/** One daemon thread for every pending dump, so none depends on a dispatcher or kotlinx's timer. */
private val StallDumpTimer =
    ScheduledThreadPoolExecutor(1) { task -> Thread(task, "stall-dump").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
    }
