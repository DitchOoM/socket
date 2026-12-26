@file:JvmName("KnBenchJvm")

package com.ditchoom.benchmark.native

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val ok = runBlocking { runCli(args, JvmPlatform) }
    exitProcess(if (ok) 0 else 2)
}

private object JvmPlatform : Platform {
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
    private val collectors = ManagementFactory.getGarbageCollectorMXBeans()

    override val isDebug: Boolean = false

    override val target: String = "jvm-${System.getProperty("os.name").lowercase().replace(" ", "")}-${System.getProperty("os.arch")}-jdk${Runtime.version().feature()}"

    override fun cpuSeconds(): Double = os.processCpuTime / 1e9

    override fun collectionCount(): Long = collectors.sumOf { it.collectionCount.coerceAtLeast(0) }

    override fun heapBytesAfterLastCollection(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    /** Bytes every thread of the process allocated across [ops] runs, exact (getThreadAllocatedBytes), median of [rounds]; objects are not counted. */
    override suspend fun countAllocation(
        ops: Int,
        rounds: Int,
        op: suspend () -> Unit,
    ): Allocation? {
        repeat(ops / 4) { op() }
        val perOp = ArrayList<Double>(rounds)
        repeat(rounds) {
            val before = allocatedBytes()
            repeat(ops) { op() }
            perOp += (allocatedBytes() - before).toDouble() / ops
        }
        perOp.sort()
        return Allocation(Double.NaN, Double.NaN, Double.NaN, rounds, 0, bytesMedian = perOp[perOp.size / 2])
    }

    /** Threads that ended between two reads take their bytes with them, so the sum is of the live threads: a lower bound. */
    private fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(threads.allThreadIds).sumOf { it.coerceAtLeast(0) }
}

internal actual fun readText(path: String): String = java.io.File(path).readText()
