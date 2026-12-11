@file:OptIn(NativeRuntimeApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.benchmark.native

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.system.exitProcess
import kotlin.time.Duration


/**
 * knbench [--list] [--bench name[,name...]|all] [--cert-dir dir] [--warmup-ms 3000] [--iterations 5] [--iteration-ms 1000] [--no-alloc]
 *
 * Prints one line a benchmark: `KNB-JSON {...}`. Each benchmark runs in the one process, one after the other; the A/B script
 * starts a process for each so that the heap and the collector start fresh.
 */
fun main(args: Array<String>) {
    val options = parse(args)
    if ("--list" in args) {
        names().forEach(::println)
        return
    }
    if (kotlin.native.Platform.isDebugBinary) {
        println("# WARNING: debug binary: numbers are not comparable; link a release executable")
    }
    val certDir = options["cert-dir"] ?: error("--cert-dir <dir with cert.crt and cert.key> is required (quic/testcerts)")
    val wanted = (options["bench"] ?: "all").split(',')
    val chosen = ALL.map { it() }.filter { "all" in wanted || it.name in wanted }
    check(chosen.isNotEmpty()) { "no benchmark named $wanted; --list names them" }
    val platform = NativePlatform
    runBlocking {
        for (bench in chosen) {
            val line =
                runBench(
                    bench,
                    Config(certDir),
                    platform,
                    warmupMillis = options["warmup-ms"]?.toLong() ?: 3_000,
                    iterations = options["iterations"]?.toInt() ?: 5,
                    iterationMillis = options["iteration-ms"]?.toLong() ?: 1_000,
                    allocation = "--no-alloc" !in args,
                )
            println("KNB-JSON $line")
        }
    }
    exitProcess(0)
}

private fun parse(args: Array<String>): Map<String, String> {
    val out = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--") && a != "--list" && a != "--no-alloc") {
            out[a.removePrefix("--")] = args.getOrNull(i + 1) ?: error("$a needs a value")
            i++
        }
        i++
    }
    return out
}

private object NativePlatform : Platform {
    override val target: String = kotlin.native.Platform.cpuArchitecture.name.lowercase() + "-" + kotlin.native.Platform.osFamily.name.lowercase()

    override fun collectionCount(): Long = GC.lastGCInfo?.epoch ?: 0

    override fun heapBytesAfterLastCollection(): Long =
        GC.lastGCInfo
            ?.memoryUsageAfter
            ?.values
            ?.sumOf { it.totalObjectsSizeBytes } ?: 0

    /**
     * Kotlin/Native has no allocation counter; what it has is the collector's account of each collection: the objects its sweep
     * found (freed and kept). With the collector held off between two collections, the objects the second one found less those
     * the first one kept are every object allocated in between by every thread of the process. That count is exact; the byte
     * counts are not (the allocator charges whole pages), so only objects are reported. A window another collection cut into is
     * not read. (The same method as quic's allocation gates, src/allocationCountNativeTest.)
     */
    override suspend fun countAllocation(
        ops: Int,
        rounds: Int,
        op: suspend () -> Unit,
    ): Allocation? {
        if (kotlin.native.Platform.isDebugBinary) return null
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        val counts = ArrayList<Long>(rounds)
        var interrupted = 0
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            repeat(ops / 4) { op() }
            GC.collect()
            while (counts.size < rounds && interrupted <= rounds) {
                GC.collect()
                val start = last()
                repeat(ops) { op() }
                GC.collect()
                val end = last()
                if (end.epoch != start.epoch + 1) {
                    interrupted++
                    continue
                }
                counts += found(end) - kept(start)
            }
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
        }
        if (counts.isEmpty()) return null
        val sorted = counts.sorted().map { it.toDouble() / ops }
        return Allocation(sorted.first(), sorted[sorted.size / 2], sorted.last(), counts.size, interrupted)
    }

    private fun last(): GCInfo = GC.lastGCInfo ?: error("the collector reported no collection")

    private fun found(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }

    private fun kept(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.keptCount }

    private const val HELD_OFF = 2L shl 30
}
