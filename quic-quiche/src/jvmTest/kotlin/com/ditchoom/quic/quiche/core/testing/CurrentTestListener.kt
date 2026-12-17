package com.ditchoom.quic.quiche.core.testing

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.lang.management.ManagementFactory

/**
 * Names the test that is running, where a native abort cannot take it away. Gradle reports a test's start in batches, so when quiche
 * aborts the JVM (a Rust panic with `panic = abort`) the log can name a test that started well before, or none. This listener writes
 * `TEST RUNNING <class>.<method>` to the process's own stderr, unbuffered and ahead of whatever the next test prints, and keeps the
 * same name in `current-test-<pid>.txt` under the directory `quiche.currentTest` names (overwritten per test, so the file left behind
 * by a dead JVM is the test it died in). Found by `ServiceLoader`; does nothing when the property is unset.
 */
class CurrentTestListener : TestExecutionListener {
    private val dir: File? = System.getProperty("quiche.currentTest")?.let(::File)
    private val raw = FileOutputStream(FileDescriptor.err)
    private val file: File? =
        dir?.let {
            it.mkdirs()
            File(it, "current-test-${ProcessHandle.current().pid()}.txt")
        }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (dir == null || !testIdentifier.isTest) return
        val name = nameOf(testIdentifier)
        raw.write(
            "TEST RUNNING $name (pid ${ProcessHandle.current().pid()}, ${ManagementFactory.getRuntimeMXBean().uptime} ms)\n".toByteArray(),
        )
        raw.flush()
        file?.writeText("$name\n")
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (dir == null || !testIdentifier.isTest) return
        file?.writeText("(between tests; last finished: ${nameOf(testIdentifier)})\n")
    }

    private fun nameOf(test: TestIdentifier): String =
        when (val source = test.source.orElse(null)) {
            is MethodSource -> "${source.className}.${source.methodName}"
            else -> test.displayName
        }
}
