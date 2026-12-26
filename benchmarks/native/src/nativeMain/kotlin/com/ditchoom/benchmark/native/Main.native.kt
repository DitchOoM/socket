@file:OptIn(NativeRuntimeApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.benchmark.native

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.CLOCKS_PER_SEC
import platform.posix.clock
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.system.exitProcess
import kotlin.time.Duration


fun main(args: Array<String>) {
    val ok = runBlocking { runCli(args, NativePlatform) }
    exitProcess(if (ok) 0 else 2)
}

private object NativePlatform : Platform {
    override val isDebug: Boolean = kotlin.native.Platform.isDebugBinary

    // clock(): the process's CPU time (user + system, every thread), the same on Linux and macOS.
    override fun cpuSeconds(): Double = clock().toDouble() / CLOCKS_PER_SEC.toDouble()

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

internal actual fun readText(path: String): String {
    val file = checkNotNull(fopen(path, "r")) { "cannot read $path" }
    return memScoped {
        val line = allocArray<ByteVar>(LINE)
        buildString { while (fgets(line, LINE, file) != null) append(line.toKString()) }
    }.also { fclose(file) }
}

private const val LINE = 1024
