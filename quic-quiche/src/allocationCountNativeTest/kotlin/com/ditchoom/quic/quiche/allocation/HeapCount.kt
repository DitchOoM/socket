@file:OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche.allocation

import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.MemoryUsage
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.TimeSource

/** What [countHeap] counted. */
internal sealed interface HeapCount {
    /** A debug binary allocates several times the objects of the release one for the same code: it is not counted. */
    data object DebugBinary : HeapCount

    class Counted(
        /** Objects the process allocated per operation: exact, and what a gate holds. */
        val objects: Spread,
        /** The heap's growth per operation, by whole allocator pages: reported only. */
        val pageBytes: Spread,
        val nanos: Spread,
        val rounds: Int,
        /** Windows another collection cut into, which were not read. */
        val interrupted: Int,
    ) : HeapCount
}

/**
 * Kotlin/Native has no allocation counter. What it has is the collector's account of each collection: the objects its
 * sweep found (freed and kept) and the heap's object bytes before and after. With the collector held off between two
 * collections, the objects the second one found less those the first one kept are every object allocated in between,
 * by every thread of the process: the caller, a client's loop, an in-process server and anything else running. That
 * count is exact. The byte counts are not: the allocator charges a thread's page when it takes one, so the bytes grow by
 * whole pages (256 KiB). A window another collection interrupted is not read. Kotlin objects only (no malloc), and no
 * thread's share apart from the rest; the floor is whatever the process's idle threads allocate in a window.
 */
internal suspend fun countHeap(
    label: String,
    rig: Rig,
): HeapCount {
    if (kotlin.native.Platform.isDebugBinary) return HeapCount.DebugBinary
    repeat(WARM_ROUNDS) { repeat(rig.ops) { rig.op() } }
    val interval = GC.regularGCInterval
    val least = GC.minHeapBytes
    val objects = ArrayList<Long>(ROUNDS)
    val pages = ArrayList<Long>(ROUNDS)
    val nanos = ArrayList<Long>(ROUNDS)
    val interrupted = ArrayList<String>()
    try {
        holdOff()
        while (objects.size < ROUNDS) {
            if (interrupted.size > ROUNDS) fail("$label: windows interrupted by another collection: $interrupted")
            GC.collect()
            val start = lastCollection()
            repeat(rig.ops) { rig.op() }
            GC.collect()
            val end = lastCollection()
            if (end.epoch != start.epoch + 1) {
                interrupted += "${start.epoch}->${end.epoch}"
                continue
            }
            objects += found(end) - kept(start)
            pages += bytes(end.memoryUsageBefore) - bytes(start.memoryUsageAfter)
            val began = TimeSource.Monotonic.markNow()
            repeat(rig.ops) { rig.op() }
            nanos += began.elapsedNow().inWholeNanoseconds
        }
    } finally {
        GC.minHeapBytes = least
        GC.regularGCInterval = interval
    }
    return HeapCount.Counted(
        objects = Spread.of(objects, rig.ops),
        pageBytes = Spread.of(pages, rig.ops),
        nanos = Spread.of(nanos, rig.ops),
        rounds = ROUNDS,
        interrupted = interrupted.size,
    )
}

/**
 * Holds the collector off until [GC.collect]: no timer, and a heap trigger out of reach. The adaptive scheduler collects
 * when the heap reaches its trigger, `heapTriggerCoefficient` of the target heap, and it recomputes that trigger only
 * after a collection with `autotune` on (from the live bytes, at least `minHeapBytes`). With `autotune` off it keeps the
 * trigger the last tuned collection left, however high `targetHeapBytes` is set; so `autotune` stays on, `minHeapBytes`
 * is raised, and one collection moves the trigger to it.
 */
private fun holdOff() {
    GC.regularGCInterval = Duration.INFINITE
    GC.minHeapBytes = HELD_OFF
    GC.collect()
    assertTrue(GC.autotune && GC.targetHeapBytes >= HELD_OFF, "the collector not held off: target ${GC.targetHeapBytes}")
}

private fun lastCollection(): GCInfo = GC.lastGCInfo ?: fail("the collector reported no collection")

/** Every object [info]'s sweep found: those it freed and those it kept. */
private fun found(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }

private fun kept(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.keptCount }

private fun bytes(usage: Map<String, MemoryUsage>): Long = usage.values.sumOf { it.totalObjectsSizeBytes }

private const val WARM_ROUNDS = 3
private const val ROUNDS = 8
private const val HELD_OFF = 2L shl 30
