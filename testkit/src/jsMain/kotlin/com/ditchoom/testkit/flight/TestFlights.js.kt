@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.nodeModule

// Files: on Node a bundle is written with `fs` under `CORE_FLIGHT_DIR` (the Gradle test task sets it to the module's build/core-flight, which
// CI uploads). A browser has no files: each file is printed to the test log as a marker line (FlightMarker.kt) that scripts/ci-red extracts.
// No QUIC engine runs on this platform, so only a failure's own files (and a testkit network's replay) are written.

private fun isNode(): Boolean = js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean

private fun env(name: String): String = js("(typeof process !== 'undefined' && process.env && process.env[name]) || ''") as String

private fun cwd(): String = js("process.cwd()") as String

private fun logLine(line: String) {
    js("console.log(line)")
}

internal actual fun flightDirectory(): String =
    if (isNode()) env("CORE_FLIGHT_DIR").ifEmpty { cwd() + "/build/core-flight" } else "core-flight"

internal actual fun makeDirectories(path: String): Boolean {
    if (!isNode()) return true // a browser has no directories: a file is a log line
    return try {
        nodeModule("fs").mkdirSync(path, js("({ recursive: true })"))
        true
    } catch (e: Throwable) {
        false
    }
}

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean {
    if (!isNode()) {
        logLine(flightMarkerLine(path, text.encodeToByteArray()))
        return true
    }
    return try {
        nodeModule("fs").writeFileSync(path, text)
        true
    } catch (e: Throwable) {
        false
    }
}

internal actual fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean {
    val at = bytes.position()

    // Node's fs and the log line both take an array: the boundary copy of a file that is written once, on failure.
    @Suppress("NoByteArrayInProd")
    val array = bytes.readByteArray(bytes.remaining())
    bytes.position(at)
    if (!isNode()) {
        logLine(flightMarkerLine(path, array))
        return true
    }
    val encoded =
        kotlin.io.encoding.Base64
            .encode(array)
    return try {
        nodeModule("fs").writeFileSync(path, nodeModule("buffer").Buffer.from(encoded, "base64"))
        true
    } catch (e: Throwable) {
        false
    }
}

internal actual fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer = throw RecordingFileUnreadable(filePathOf(path))

internal actual fun appendText(
    path: String,
    text: String,
): Boolean {
    if (!isNode()) {
        logLine(flightMarkerLine(path, text.encodeToByteArray()))
        return true
    }
    return try {
        nodeModule("fs").appendFileSync(path, text)
        true
    } catch (e: Throwable) {
        false
    }
}

internal actual fun repoRelative(path: String): String {
    val root = env("CORE_FLIGHT_ROOT")
    return if (root.isEmpty()) path else path.removePrefix("$root/")
}

internal actual fun flightLane(): String = env("CORE_FLIGHT_LANE").ifEmpty { env("GITHUB_JOB") }.ifEmpty { "local" }

internal actual fun platformTraces(): PlatformTraces = PlatformTraces.None

internal actual fun isTestAbort(failure: Throwable): Boolean = false

internal actual fun testNameOf(site: Throwable): SiteName = SiteName.Unread

internal actual fun captureHeavyIds(): String = ""

internal actual fun newFlightSpill(
    test: TestName,
    directory: String,
): com.ditchoom.trace.FlightSpill? = null

internal actual fun flightLimitBytes(): Long = com.ditchoom.trace.FlightEvidence.DEFAULT_LIMIT_BYTES
