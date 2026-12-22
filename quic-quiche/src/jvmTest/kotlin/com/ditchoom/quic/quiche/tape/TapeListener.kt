package com.ditchoom.quic.quiche.tape

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.File

/**
 * Keeps the tape of the core's calls for every test of a JVM test task and writes it into the failure bundle when the test fails:
 * `<Class>/<method>.tape-1.qtape`, the tapes of every api the test made one after the other, and beside it `<method>.tape-1.qtape.txt`,
 * the same calls as text. A passing test writes nothing. A tape past its cap is written too: it says how many calls it lost.
 * Off where the task measures the production path (`core.flight.ring=off`: allocation, speed and Lincheck tasks) and with `-Dquic.tape=off`.
 * `-Dquic.tape.stats=<file>` appends one line per test with a tape (calls, bytes, cut) instead of keeping anything: what the sizes of real
 * tests are. `-Dquic.tape.keep=<folder>` writes every test's tape there, the passing ones too ([EveryTapeReplaysTests]). Found by `ServiceLoader`; the replay of a tape ([TapeReplay]) sets its own mode and is not touched.
 */
class TapeListener : TestExecutionListener {
    private val stats: File? = System.getProperty("quic.tape.stats")?.let(::File)
    private val keepAll: File? = System.getProperty("quic.tape.keep")?.let(::File)

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        if (System.getProperty("core.replay.file") != null) return
        val off = System.getProperty("core.flight.ring") == "off" || System.getProperty("quic.tape") == "off"
        TapeBook.mode = if (off) TapeMode.Off else TapeMode.Record
    }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (testIdentifier.isTest) TapeBook.begin()
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!testIdentifier.isTest) return
        val tapes = TapeBook.take()
        if (tapes.isEmpty()) return
        try {
            keep(tapes, testIdentifier, testExecutionResult)
        } finally {
            tapes.forEach { it.release() }
        }
    }

    private fun keep(
        tapes: List<Tape>,
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        val source = testIdentifier.source.orElse(null) as? MethodSource
        val name = if (source == null) testIdentifier.displayName else "${source.className}.${source.methodName}"
        if (stats != null) {
            val lines =
                tapes.joinToString("") {
                    "$name calls=${it.calls} bytes=${it.size * 8} cut=${it.cut} overlapped=${it.overlapped} order=${TapeData(
                        emptyMap(),
                        it.snapshot(),
                    ).order()} passed=${testExecutionResult.status != TestExecutionResult.Status.FAILED}\n"
                }
            synchronized(this) { stats.appendText(lines) }
            lines.lineSequence().filter { it.isNotEmpty() }.forEach { System.err.println("TAPESTATS " + it) }
        }
        val failed = testExecutionResult.status == TestExecutionResult.Status.FAILED
        if (source == null || (!failed && keepAll == null)) return
        val failure = testExecutionResult.throwable.orElse(null)
        val directory =
            File(
                keepAll?.path ?: System.getProperty("core.flight.dir") ?: (System.getProperty("java.io.tmpdir") + "/core-flight"),
                source.className.substringAfterLast('.'),
            )
        val kept = tapes.filter { it.calls > 0 }
        if (kept.isEmpty()) return
        directory.mkdirs()
        val header =
            linkedMapOf(
                "class" to source.className,
                "method" to source.methodName,
                "failure" to failureSignature(failure),
            )
        val data = TapeData.of(header, kept)
        val file = File(directory, "${source.methodName}.tape-1.qtape")
        file.writeBytes(data.encode())
        File(directory, "${file.name}.txt").writeText(data.tapes().joinToString("\n") { TapeDump.render(it) })
        val lost = kept.sumOf { it.lost }
        val told =
            (if (lost > 0) ", cut: the last $lost not kept" else "") + (if (kept.any { it.overlapped }) ", two threads overlapped" else "")
        System.err.println("tape: ${file.path} (${kept.sumOf { it.calls }} calls$told)")
    }

    companion object {
        /** A failure as a name that survives a rerun: its class and first line, the numbers (ports, times, ids) and hex runs blanked. */
        fun failureSignature(failure: Throwable?): String {
            if (failure == null) return "none"
            val first = (failure.message ?: "").lineSequence().firstOrNull().orEmpty()
            val named = first.replace(Regex("@[0-9a-fA-F]+"), "@").replace(Regex("0x[0-9a-fA-F]+|[0-9]+"), "#")
            return failure.javaClass.name + ": " + named.take(200)
        }

        /** A signature as two runs of one failure agree on it: an object's identity (`@` and what follows it) does not count. */
        fun comparable(signature: String): String = signature.replace(Regex("@[#0-9a-fA-F]*"), "@")
    }
}
