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
