package com.ditchoom.testkit.evidence

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes the deterministic numbers a test already measures (bytes or objects per operation, syscalls, thread hops) to
 * `build/perf-evidence/<test class>.jsonl`, one JSON object per line, so CI can keep them for later performance analysis.
 * The record is the one `:quic`'s `PerfGates` writes to `build/perf-gates/`, so `.github/scripts/perf-trend.py merge` joins
 * both into one file per run. Counts and bytes only: a wall-clock value is not evidence from a shared runner.
 *
 * A class's file starts over the first time this JVM writes to it. Recording never fails a test: the assertion is the
 * gate, this is its evidence.
 */
object PerfEvidence {
    private val started = ConcurrentHashMap.newKeySet<String>()

    private val runtime: String by lazy {
        "\"os\":${quoted(System.getProperty("os.name"))},\"arch\":${quoted(System.getProperty("os.arch"))}," +
            "\"jdk\":${quoted(Runtime.version().feature().toString())}"
    }

    /** Records that [metric] of [test] in [owner] measured [value] [unit], against [gate] when the test asserts one. */
    fun record(
        owner: Class<*>,
        test: String,
        metric: String,
        value: Double,
        unit: String,
        gate: Double = Double.NaN,
    ) {
        val line =
            "{\"test\":${quoted("${owner.simpleName}.$test")},\"metric\":${quoted(metric)},\"value\":${number(value)}," +
                "\"gate\":${number(gate)},\"unit\":${quoted(unit)},$runtime}\n"
        try {
            val file = DIRECTORY.resolve("${owner.simpleName}.jsonl")
            Files.createDirectories(DIRECTORY)
            if (started.add(owner.name)) {
                Files.writeString(file, line)
            } else {
                Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            }
        } catch (failed: java.io.IOException) {
            System.err.println("PerfEvidence: could not record $metric of $test: $failed")
        }
    }

    /** [record] for a whole number. */
    fun record(
        owner: Class<*>,
        test: String,
        metric: String,
        value: Long,
        unit: String,
        gate: Long? = null,
    ) = record(owner, test, metric, value.toDouble(), unit, gate?.toDouble() ?: Double.NaN)

    private val DIRECTORY: Path = Paths.get(System.getProperty("user.dir"), "build", "perf-evidence")

    private fun number(value: Double): String = if (value.isFinite()) "%.4f".format(java.util.Locale.ROOT, value) else "null"

    private fun quoted(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
