package com.ditchoom.testkit.flight

import com.ditchoom.buffer.bytes
import java.nio.file.Paths

internal fun jvmMakeDirectories(path: String): Boolean = java.io.File(path).let { it.isDirectory || it.mkdirs() }

internal fun jvmWriteTextFile(
    path: String,
    text: String,
): Boolean =
    try {
        java.io.File(path).writeText(text)
        true
    } catch (failed: java.io.IOException) {
        false
    }

/** [bytes] (from its position to its limit, not moved) as the file [path]. */
internal fun jvmWriteBytesFile(
    path: String,
    bytes: com.ditchoom.buffer.ReadBuffer,
): Boolean =
    try {
        val at = bytes.position()

        // The file API of the platform takes an array: the boundary copy of a file that is written once, on failure.
        @Suppress("NoByteArrayInProd")
        val array = bytes.readByteArray(bytes.remaining())
        bytes.position(at)
        java.io.File(path).writeBytes(array)
        true
    } catch (failed: java.io.IOException) {
        false
    }

/** The file [path] read into a buffer of [memory]. @throws RecordingFileUnreadable when it cannot be read. */
internal fun jvmReadBytesFile(
    path: String,
    memory: com.ditchoom.buffer.BufferFactory,
): com.ditchoom.buffer.PlatformBuffer =
    try {
        // The file API of the platform gives an array: the boundary copy of a file read once.
        @Suppress("NoByteArrayInProd")
        val array = java.io.File(path).readBytes()
        val buffer = memory.allocate(maxOf(1, array.size).bytes)
        buffer.writeBytes(array, 0, array.size)
        buffer.resetForRead()
        buffer
    } catch (failed: java.io.IOException) {
        throw RecordingFileUnreadable(path)
    }

/** JUnit 4's and the JUnit Platform's skip exceptions, by name: this module does not depend on either. */
private val ABORTS =
    setOf("org.junit.AssumptionViolatedException", "org.junit.internal.AssumptionViolatedException", "org.opentest4j.TestAbortedException")

internal fun jvmIsTestAbort(failure: Throwable): Boolean =
    generateSequence<Class<*>>(failure.javaClass) { it.superclass }.any {
        it.name in
            ABORTS
    }

internal fun jvmTestNameOf(site: Throwable): SiteName = outermostTestFrame(site.stackTrace.map { it.className to it.methodName })

internal fun jvmAppendText(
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

internal fun jvmSetting(
    property: String,
    variable: String,
): String = System.getProperty(property).orEmpty().ifEmpty { System.getenv(variable).orEmpty() }

internal fun jvmRepoRelative(path: String): String {
    val root = jvmSetting("core.flight.root", "CORE_FLIGHT_ROOT").ifEmpty { System.getProperty("user.dir") }
    // Path, not a "$root/" prefix: a Windows path spells its separators with backslashes, and the manifest spells them with slashes.
    val under = Paths.get(path)
    val base = Paths.get(root)
    val relative = if (under.startsWith(base)) base.relativize(under).toString() else path
    return relative.replace(java.io.File.separatorChar, '/')
}

internal fun jvmFlightLane(): String =
    jvmSetting("core.flight.lane", "CORE_FLIGHT_LANE").ifEmpty { System.getenv("GITHUB_JOB").orEmpty() }.ifEmpty { "local" }

internal fun jvmPlatformTraces(): PlatformTraces {
    val qlog = jvmSetting("quic.qlog.dir", "QUIC_QLOG_DIR")
    val inQlog =
        if (qlog.isEmpty()) {
            emptyList()
        } else {
            java.io
                .File(qlog)
                .listFiles()
                .orEmpty()
                .filter { it.isFile }
        }
    val keyLog = java.io.File(System.getenv("SSLKEYLOGFILE").orEmpty())
    val files = if (keyLog.isFile) inQlog + keyLog else inQlog
    return PlatformTraces(files.associate { it.path to FileStamp.Present(it.lastModified(), it.length()) })
}
