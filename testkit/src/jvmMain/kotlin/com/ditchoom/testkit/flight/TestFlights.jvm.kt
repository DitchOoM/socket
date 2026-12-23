package com.ditchoom.testkit.flight

/** The `core.flight.dir` property, else `CORE_FLIGHT_DIR`, else this process's temp directory. */
internal actual fun flightDirectory(): String =
    System.getProperty("core.flight.dir")
        ?: System.getenv("CORE_FLIGHT_DIR")
        ?: (System.getProperty("java.io.tmpdir") + "/core-flight")

internal actual fun makeDirectories(path: String): Boolean = jvmMakeDirectories(path)

internal actual fun writeTextFile(
    path: String,
    text: String,
): Boolean = jvmWriteTextFile(path, text)

internal actual fun writeBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean = jvmWriteBytesFile(path, bytes)

internal actual fun readBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer = jvmReadBytesFile(path, memory)

internal actual fun isTestAbort(failure: Throwable): Boolean = jvmIsTestAbort(failure)

internal actual fun testNameOf(site: Throwable): SiteName = jvmTestNameOf(site)

internal actual fun appendText(
    path: String,
    text: String,
): Boolean =
    try {
        java.nio.file.Files.writeString(
            java.nio.file.Path
                .of(path),
            text,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND,
        )
        true
    } catch (failed: java.io.IOException) {
        false
    }

internal actual fun repoRelative(path: String): String = jvmRepoRelative(path)

internal actual fun flightLane(): String = jvmFlightLane()

internal actual fun platformTraces(): PlatformTraces = jvmPlatformTraces()

internal actual fun captureHeavyIds(): String = jvmSetting("core.capture.heavy", "CORE_CAPTURE_HEAVY")

internal actual fun newFlightSpill(
    test: TestName,
    directory: String,
): com.ditchoom.trace.FlightSpill? =
    if (System.getProperty("core.flight.spill") == "off") null else JvmFlightSpill("$directory/${test.testClass}", test.method)

internal actual fun flightLimitBytes(): Long =
    System.getProperty("core.flight.limit.bytes")?.toLongOrNull() ?: com.ditchoom.trace.FlightEvidence.DEFAULT_LIMIT_BYTES
