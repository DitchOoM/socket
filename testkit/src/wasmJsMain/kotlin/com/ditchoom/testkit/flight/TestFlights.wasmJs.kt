package com.ditchoom.testkit.flight

// No QUIC engine runs on this platform, so no connection ever hands a recording on and nothing is written.

internal actual fun flightDirectory(): String = "core-flight"

internal actual fun makeDirectories(path: String): Boolean = false

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean = false

internal actual fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean = false

internal actual fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer = throw RecordingFileUnreadable(path)

internal actual fun appendText(
    path: String,
    text: String,
): Boolean = false

internal actual fun repoRelative(path: String): String = path

internal actual fun flightLane(): String = "local"

internal actual fun platformTraces(): PlatformTraces = PlatformTraces.None

internal actual fun isTestAbort(failure: Throwable): Boolean = false

internal actual fun testNameOf(site: Throwable): SiteName = SiteName.Unread

internal actual fun captureHeavyIds(): String = ""

internal actual fun newFlightSpill(
    test: TestName,
    directory: String,
): com.ditchoom.trace.FlightSpill? = null

internal actual fun flightLimitBytes(): Long = com.ditchoom.trace.FlightEvidence.DEFAULT_LIMIT_BYTES
