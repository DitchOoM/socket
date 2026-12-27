package com.ditchoom.testsuite.quic

import com.ditchoom.file.path.FilePath
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

actual fun isAppleKNative(): Boolean = false

// Android: an instrumented test has no host path, so this is null there, and nothing on Android pins the CA.
actual fun readHarnessCaCertPem(path: FilePath): String? =
    java.io
        .File(path.text)
        .takeIf { it.isFile && it.canRead() }
        ?.readText()
        ?.trim()

// Android: an instrumented test inherits the DEVICE's environment, so this is off there unless a device sets it.
internal actual fun traceRingRequested(): Boolean = System.getenv("QUIC_TEST_TRACE_RING") == "1"

actual fun isKotlinNative(): Boolean = false

// A device is not the host the harness's peer publishes on: its loopback is its own. An emulator reaches the peer at
// 10.0.2.2 and a phone through the network, which the Android instrumented classes resolve from the lane's arguments
// (HarnessEndpoints); this suite names the host's own loopback, so an attempt from a device waits out its whole connect
// (10 s a test) to learn what the platform already says. The skip is the same, recorded as the harness's reach, at once.
actual fun quicHarnessAvailability(): QuicHarnessAvailability =
    if (System.getProperty("java.vendor") == "The Android Project") {
        QuicHarnessAvailability.Unavailable(
            SkipReason.HarnessUnreachableFromDevice(
                "127.0.0.1 on a device is the device itself, not the host the quic-echo peer publishes on; the Android " +
                    "instrumented classes reach the peer through HarnessEndpoints (10.0.2.2 on an emulator)",
            ),
            SkipGate.HostCannotProvideIt("a route from the device to the harness's loopback"),
        )
    } else {
        QuicHarnessAvailability.Available
    }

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
internal val StallDumpTimer =
    ScheduledThreadPoolExecutor(1) { task -> Thread(task, "stall-dump").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
    }
