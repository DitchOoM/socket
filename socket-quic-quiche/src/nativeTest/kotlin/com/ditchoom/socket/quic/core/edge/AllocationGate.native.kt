@file:OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.socket.quic.core.edge

import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.MemoryUsage
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Kotlin/Native has no allocation counter. What it has is the collector's account of each collection: the objects its
 * sweep found (freed and kept) and the heap's object bytes before and after. With the collector held off between two
 * collections, the objects the second one found less those the first one kept are every object allocated in between,
 * by every thread of the process: the caller, the client's loop, the in-process server and anything else running. That
 * count is exact, and it is what is gated. The byte counts are not: the allocator charges a thread's page when it takes
 * one, so the bytes grow by whole pages (256 KiB) and are reported only. A window another collection interrupted is
 * not read. The gate sees Kotlin objects only (no malloc) and cannot split a thread's share from the rest; its floor is
 * whatever the process's idle threads allocate in a window.
 */
internal fun platformAllocationGate(): AllocationGate = HeapAccountGate

private object HeapAccountGate : AllocationGate {
    override suspend fun check(
        gate: CoreGate,
        rig: Rig,
    ) {
        // The pins are the release binary's counts; a debug binary allocates several times as many objects for the same
        // code, so it is not judged. Any runner of a debug test binary (Gradle or the binary run directly) sees this.
        if (kotlin.native.Platform.isDebugBinary) {
            println(
                "SKIPPED-VACUOUS: ${gate.label}: a debug binary is not the code the pins were taken on " +
                    "(nativeAllocationGate runs the release one)",
            )
            return
        }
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
                if (interrupted.size > ROUNDS) fail("${gate.label}: windows interrupted by another collection: $interrupted")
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
        val pin = heapPinOf(gate)
        val counted = Spread.of(objects, rig.ops)
        val line =
            "[allocation gate] ${gate.label}: process $counted objects/op (pin $pin), heap growth by pages " +
                "${Spread.of(pages, rig.ops)} B/op, ${Spread.of(nanos, rig.ops)} ns/op, ${rig.ops} ops x $ROUNDS rounds " +
                "(${interrupted.size} windows interrupted)"
        println(line)
        assertTrue(counted.min <= pin, line)
    }

    /**
     * Holds the collector off until [GC.collect]: no timer, and a heap trigger out of reach. The adaptive scheduler
     * collects when the heap reaches its trigger, `heapTriggerCoefficient` of the target heap, and it recomputes that
     * trigger only after a collection with `autotune` on (from the live bytes, at least `minHeapBytes`). With `autotune`
     * off it keeps the trigger the last tuned collection left, however high `targetHeapBytes` is set; so `autotune` stays
     * on, `minHeapBytes` is raised, and one collection moves the trigger to it.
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
}

/**
 * The most objects the process may allocate per operation on Kotlin/Native: the min of the rounds is held to it.
 * Measured on macOS arm64 (the -opt binary), with about 15 % above the most a round's min reached.
 */
private fun heapPinOf(gate: CoreGate): Double =
    when (gate) {
        CoreGate.OneStreamEcho -> 103.0
        CoreGate.DatagramEcho -> 69.0
        // The lent write's pin, which a send that joins the open chunk stays under; re-pinned when alpha04 measures it.
        CoreGate.ValueSend -> 14.0
        // Nothing per copy; the pin leaves the process's idle threads 100 objects a round, below one object per copy.
        CoreGate.IndexedCopy -> 0.05
    }
