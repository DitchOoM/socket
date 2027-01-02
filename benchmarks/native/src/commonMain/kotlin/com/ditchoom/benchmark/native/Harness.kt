package com.ditchoom.benchmark.native

import kotlin.time.TimeSource

/**
 * One benchmark, in the shape of the JVM module's JMH classes. [op] is one complete exchange (a round trip, a stream, a burst, a
 * bulk transfer); [unitsPerOp] says how many throughput units one op carries (16 MiB for the bulk transfer, 1024 messages for the
 * burst, 1 for a round trip). A latency benchmark reports each op's own time (mean, p50, p99), a throughput one reports units a second.
 */
internal abstract class Bench(
    val name: String,
    val kind: Kind,
    val unitsPerOp: Int = 1,
    val unit: String = "ops",
) {
    enum class Kind { Latency, Throughput }

    /** Ops the allocation pass runs in one round. */
    open val allocationOps: Int = 2_000

    abstract suspend fun setUp(config: Config)

    abstract suspend fun op()

    abstract suspend fun tearDown()

    /** Bytes that others moved beside the ops so far, for a benchmark that has others. */
    open fun moved(): Long = 0L
}

internal class Config(
    val certDir: String,
    /** The far end of a wire benchmark (`--host`, `--port`): QUIC on [port], plain UDP echo on [port] + 1. Unused by loopback ones. */
    val host: String? = null,
    val port: Int = 0,
)

/** One timed iteration. */
internal class Iteration(
    val ops: Long,
    val seconds: Double,
    val meanNanos: Double,
    val p50Nanos: Long,
    val p99Nanos: Long,
    val p999Nanos: Long,
    val worstNanos: Long,
    val unitsPerSecond: Double,
    /** What the others moved meanwhile ([Bench.moved]), in MiB a second. */
    val besideMibPerSecond: Double,
)

/** Objects allocated per op by every thread of the process (exact), as the least, median and most of the rounds. */
internal class Allocation(
    val objectsMin: Double,
    val objectsMedian: Double,
    val objectsMax: Double,
    val rounds: Int,
    val interrupted: Int,
    /** Bytes per op, median of the rounds, where the platform counts them (the JVM does; Kotlin/Native's allocator charges pages). */
    val bytesMedian: Double? = null,
)

/** What the collector did across the timed iterations. */
internal class GcSummary(
    val collections: Long,
    val heapBytesAfterLast: Long,
    /** CPU seconds (user + system) the whole process used across the timed iterations. */
    val cpuSeconds: Double = 0.0,
)

/** The per-platform parts: the collector's account. Implemented in nativeMain. */
internal interface Platform {
    val target: String

    /** True for a debug binary, whose numbers are not comparable. */
    val isDebug: Boolean

    /** CPU seconds (user + system) the process has used so far. */
    fun cpuSeconds(): Double

    /** Collections so far (the last collection's epoch), 0 when none ran. */
    fun collectionCount(): Long

    fun heapBytesAfterLastCollection(): Long

    /** Counts allocated objects per op for [ops] runs of [op] a round, or null when the binary is a debug one. */
    suspend fun countAllocation(
        ops: Int,
        rounds: Int,
        op: suspend () -> Unit,
    ): Allocation?
}

private const val WARM_UP_CHECK_EVERY = 16

/** Runs [bench] for [warmupMillis], then [iterations] iterations of [iterationMillis] each, then optionally its allocation pass. */
internal suspend fun runBench(
    bench: Bench,
    config: Config,
    platform: Platform,
    warmupMillis: Long,
    iterations: Int,
    iterationMillis: Long,
    allocation: Boolean,
): String {
    try {
        bench.setUp(config)
        val warm = TimeSource.Monotonic.markNow()
        var warmOps = 0L
        while (warm.elapsedNow().inWholeMilliseconds < warmupMillis || warmOps < WARM_UP_CHECK_EVERY) {
            bench.op()
            warmOps++
        }
        val before = platform.collectionCount()
        val cpuBefore = platform.cpuSeconds()
        val results = ArrayList<Iteration>(iterations)
        repeat(iterations) { results += iterate(bench, iterationMillis) }
        val gc = GcSummary(platform.collectionCount() - before, platform.heapBytesAfterLastCollection(), platform.cpuSeconds() - cpuBefore)
        val alloc =
            if (allocation) {
                platform.countAllocation(
                    if (bench.kind ==
                        Bench.Kind.Latency
                    ) {
                        bench.allocationOps
                    } else {
                        ALLOCATION_BULK_OPS
                    },
                    8,
                ) { bench.op() }
            } else {
                null
            }
        return json(bench, platform, warmupMillis, iterationMillis, results, gc, alloc)
    } finally {
        bench.tearDown()
    }
}

private const val ALLOCATION_BULK_OPS = 8

private suspend fun iterate(
    bench: Bench,
    iterationMillis: Long,
): Iteration {
    var samples = LongArray(1 shl 14)
    var n = 0
    val movedBefore = bench.moved()
    val start = TimeSource.Monotonic.markNow()
    var total = 0L
    while (true) {
        val t = TimeSource.Monotonic.markNow()
        bench.op()
        val nanos = t.elapsedNow().inWholeNanoseconds
        if (n == samples.size) samples = samples.copyOf(n * 2)
        samples[n++] = nanos
        total += nanos
        if (start.elapsedNow().inWholeMilliseconds >= iterationMillis) break
    }
    val seconds = start.elapsedNow().inWholeNanoseconds / 1e9
    val beside = (bench.moved() - movedBefore) / seconds / (1024 * 1024)
    samples.sort(0, n)
    return Iteration(
        ops = n.toLong(),
        seconds = seconds,
        meanNanos = total.toDouble() / n,
        p50Nanos = samples[(n * 0.5).toInt().coerceAtMost(n - 1)],
        p99Nanos = samples[(n * 0.99).toInt().coerceAtMost(n - 1)],
        p999Nanos = samples[(n * 0.999).toInt().coerceAtMost(n - 1)],
        worstNanos = samples[n - 1],
        besideMibPerSecond = beside,
        unitsPerSecond = n.toDouble() * bench.unitsPerOp / seconds,
    )
}

private fun json(
    bench: Bench,
    platform: Platform,
    warmupMillis: Long,
    iterationMillis: Long,
    iterations: List<Iteration>,
    gc: GcSummary,
    alloc: Allocation?,
): String =
    buildString {
        append("{\"benchmark\":\"").append(bench.name).append("\",\"target\":\"").append(platform.target)
        append("\",\"kind\":\"").append(bench.kind.name.lowercase()).append("\",\"unit\":\"").append(bench.unit)
        append("\",\"units_per_op\":").append(bench.unitsPerOp)
        append(",\"warmup_ms\":").append(warmupMillis).append(",\"iteration_ms\":").append(iterationMillis)
        append(",\"iterations\":[")
        iterations.forEachIndexed { i, it ->
            if (i > 0) append(',')
            append("{\"ops\":").append(it.ops)
            append(",\"seconds\":").append(it.seconds)
            append(",\"mean_ns\":").append(it.meanNanos)
            append(",\"p50_ns\":").append(it.p50Nanos)
            append(",\"p99_ns\":").append(it.p99Nanos)
            append(",\"p999_ns\":").append(it.p999Nanos)
            append(",\"worst_ns\":").append(it.worstNanos)
            append(",\"beside_mib_s\":").append(it.besideMibPerSecond)
            append(",\"units_per_s\":").append(it.unitsPerSecond).append('}')
        }
        append(
            "],\"gc\":{\"collections\":",
        ).append(
            gc.collections,
        ).append(",\"heap_bytes_after_last\":")
            .append(gc.heapBytesAfterLast)
            .append(",\"cpu_s\":")
            .append(gc.cpuSeconds)
            .append('}')
        if (alloc != null) {
            append(",\"alloc\":{\"objects_per_op_min\":").append(if (alloc.objectsMin.isNaN()) "null" else alloc.objectsMin.toString())
            append(",\"objects_per_op_median\":").append(if (alloc.objectsMedian.isNaN()) "null" else alloc.objectsMedian.toString())
            append(",\"objects_per_op_max\":").append(if (alloc.objectsMax.isNaN()) "null" else alloc.objectsMax.toString())
            if (alloc.bytesMedian != null) append(",\"bytes_per_op_median\":").append(alloc.bytesMedian)
            append(",\"rounds\":")
                .append(alloc.rounds)
                .append(",\"interrupted\":")
                .append(alloc.interrupted)
                .append('}')
        }
        append('}')
    }

/** The text of the small file at [path]. */
internal expect fun readText(path: String): String
