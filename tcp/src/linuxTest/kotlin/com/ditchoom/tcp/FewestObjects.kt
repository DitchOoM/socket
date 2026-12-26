@file:OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.tcp

import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.time.Duration

/** The objects [ops] calls of [pass] make: what the collector sweeps and keeps, the fewest of several windows. */
internal fun fewestObjects(
    ops: Int,
    pass: () -> Unit,
): Long {
    val interval = GC.regularGCInterval
    val least = GC.minHeapBytes
    try {
        // No collection of the runtime's own inside a window: only the two around it count.
        GC.regularGCInterval = Duration.INFINITE
        GC.minHeapBytes = 1L shl 30
        repeat(ops) { pass() }
        return (0 until WINDOWS).minOf {
            GC.collect()
            val before = keptObjects()
            repeat(ops) { pass() }
            GC.collect()
            val now = checkNotNull(GC.lastGCInfo).sweepStatistics.values
            now.sumOf { it.sweptCount + it.keptCount } - before
        }
    } finally {
        GC.regularGCInterval = interval
        GC.minHeapBytes = least
    }
}

/** What the last collection kept: the next one finds these again, and everything made since. */
private fun keptObjects(): Long = checkNotNull(GC.lastGCInfo).sweepStatistics.values.sumOf { it.keptCount }

private const val WINDOWS = 5
