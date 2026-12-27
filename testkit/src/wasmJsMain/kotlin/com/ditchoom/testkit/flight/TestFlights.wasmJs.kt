package com.ditchoom.testkit.flight

// Files: on Node a bundle is written with `fs` (Node's `process.getBuiltinModule`) under `CORE_FLIGHT_DIR` (the Gradle test task sets it to the
// module's build/core-flight, which CI uploads). A browser has no files: each file is printed to the test log as a marker line (FlightMarker.kt)
// that scripts/ci-red extracts. No QUIC engine runs on this platform, so only a failure's own files (and a testkit network's replay) are written.

@JsFun("() => typeof process !== 'undefined' && process.versions != null && process.versions.node != null")
private external fun isNode(): Boolean

@JsFun("(name) => String((typeof process !== 'undefined' && process.env && process.env[name]) || '')")
private external fun env(name: String): String

@JsFun("() => String(process.cwd())")
private external fun cwd(): String

@JsFun("(line) => { console.log(line); }")
private external fun logLine(line: String)

@JsFun("(path) => { process.getBuiltinModule('fs').mkdirSync(path, { recursive: true }); return true; }")
private external fun nodeMkdirs(path: String): Boolean

@JsFun("(path, text) => { process.getBuiltinModule('fs').writeFileSync(path, text); return true; }")
private external fun nodeWriteText(
    path: String,
    text: String,
): Boolean

@JsFun("(path, text) => { process.getBuiltinModule('fs').appendFileSync(path, text); return true; }")
private external fun nodeAppendText(
    path: String,
    text: String,
): Boolean

@JsFun("(path, b64) => { process.getBuiltinModule('fs').writeFileSync(path, Buffer.from(b64, 'base64')); return true; }")
private external fun nodeWriteBase64(
    path: String,
    b64: String,
): Boolean

private inline fun attempt(action: () -> Boolean): Boolean =
    try {
        action()
    } catch (e: Throwable) {
        false
    }

internal actual fun flightDirectory(): String =
    if (isNode()) {
        env("CORE_FLIGHT_DIR").ifEmpty {
            cwd() + "/build/core-flight"
        }
    } else {
        "core-flight"
    }

internal actual fun makeDirectories(path: String): Boolean = if (isNode()) attempt { nodeMkdirs(path) } else true

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean {
    if (!isNode()) {
        logLine(flightMarkerLine(path, text.encodeToByteArray()))
        return true
    }
    return attempt { nodeWriteText(path, text) }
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
    return attempt { nodeWriteBase64(path, encoded) }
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
    return attempt { nodeAppendText(path, text) }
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
