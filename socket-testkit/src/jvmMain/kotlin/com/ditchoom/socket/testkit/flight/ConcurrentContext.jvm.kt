package com.ditchoom.socket.testkit.flight

import java.lang.management.ManagementFactory

/**
 * This JVM, the Gradle test workers beside it (each runs its own tests, so a system-wide delta may be theirs), and the
 * load the operating system saw.
 */
internal actual fun concurrentContext(): String {
    val self = ProcessHandle.current()
    val workers =
        ProcessHandle
            .allProcesses()
            .filter { it.pid() != self.pid() && isTestWorker(it) }
            .map { "pid ${it.pid()}: ${WORKER_NAME.find(it.info().commandLine().orElse(""))?.value ?: "a Gradle worker"}" }
            .toList()
    val os = ManagementFactory.getOperatingSystemMXBean()
    return "this JVM: pid ${self.pid()}, worker ${System.getProperty("org.gradle.test.worker") ?: "none (not a Gradle test worker)"}; " +
        "${os.availableProcessors} processors, load average ${os.systemLoadAverage}\n" +
        "other Gradle test workers alive at the failure (this machine's, any build's): ${workers.size}" +
        workers.joinToString("") { "\n  $it" }
}

private fun isTestWorker(process: ProcessHandle): Boolean {
    val line = process.info().commandLine().orElse("")
    return WORKER_MARKS.any { it in line }
}

private val WORKER_NAME = Regex("Gradle Test Executor \\d+")
private val WORKER_MARKS = listOf("Gradle Test Executor", "GradleWorkerMain")
