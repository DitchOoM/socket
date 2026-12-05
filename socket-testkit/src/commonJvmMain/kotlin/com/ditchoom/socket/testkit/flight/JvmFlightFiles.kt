package com.ditchoom.socket.testkit.flight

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
    return path.removePrefix("$root/")
}

internal fun jvmFlightLane(): String =
    jvmSetting("core.flight.lane", "CORE_FLIGHT_LANE").ifEmpty { System.getenv("GITHUB_JOB").orEmpty() }.ifEmpty { "local" }

internal fun jvmPlatformTracesSince(epochMillis: Long): List<String> {
    val written = ArrayList<String>()
    val qlog = jvmSetting("quic.qlog.dir", "QUIC_QLOG_DIR")
    if (qlog.isNotEmpty()) {
        java.io
            .File(qlog)
            .listFiles()
            .orEmpty()
            .filter { it.isFile && it.lastModified() >= epochMillis }
            .sortedBy { it.name }
            .forEach { written += it.path }
    }
    val keyLog = java.io.File(System.getenv("SSLKEYLOGFILE").orEmpty())
    if (keyLog.isFile && keyLog.lastModified() >= epochMillis) written += keyLog.path
    return written
}
