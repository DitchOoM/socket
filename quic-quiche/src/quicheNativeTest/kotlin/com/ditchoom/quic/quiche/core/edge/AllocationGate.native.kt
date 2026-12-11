package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.allocation.HeapCount
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.allocation.countHeap
import kotlin.test.assertTrue

/** The collector's heap account ([countHeap]): objects the whole process allocated per operation, held to [heapPinOf]. */
internal fun platformAllocationGate(): AllocationGate = HeapAccountGate

private object HeapAccountGate : AllocationGate {
    override suspend fun check(
        gate: CoreGate,
        rig: Rig,
    ) {
        when (val counted = countHeap(gate.label, rig)) {
            // The pins are the release binary's counts. Any runner of a debug test binary (Gradle or the binary run directly) sees this.
            is HeapCount.DebugBinary ->
                println(
                    "SKIPPED-VACUOUS: ${gate.label}: a debug binary is not the code the pins were taken on " +
                        "(nativeAllocationGate runs the release one)",
                )
            is HeapCount.Counted -> {
                val pin = heapPinOf(gate)
                val line =
                    "[allocation gate] ${gate.label}: process ${counted.objects} objects/op (${pin.described()}), heap growth " +
                        "by pages ${counted.pageBytes} B/op, ${counted.nanos} ns/op, ${rig.ops} ops x ${counted.rounds} rounds " +
                        "(${counted.interrupted} windows interrupted)"
                println(line)
                when (pin) {
                    is HeapPin.Pinned -> assertTrue(counted.objects.min <= pin.objects, line)
                    is HeapPin.NotPinned -> Unit
                }
            }
        }
    }
}

/** What an operation may allocate on Kotlin/Native, or that it is reported and not yet held to anything. */
private sealed interface HeapPin {
    /** The min of the rounds is held to [objects] per operation. */
    class Pinned(
        val objects: Double,
    ) : HeapPin

    /** Counted and reported only: its unit (objects, whole process) has no JVM pin to set it against yet. */
    data object NotPinned : HeapPin

    fun described(): String =
        when (this) {
            is Pinned -> "pin $objects"
            is NotPinned -> "not pinned"
        }
}

/**
 * The most objects the process may allocate per operation on Kotlin/Native: the min of the rounds is held to it.
 * Measured on macOS arm64 (the -opt binary), with about 15 % above the most a round's min reached.
 */
private fun heapPinOf(gate: CoreGate): HeapPin =
    when (gate) {
        CoreGate.OneStreamEcho -> HeapPin.Pinned(103.0)
        CoreGate.PublicOneStreamEcho -> HeapPin.NotPinned
        CoreGate.DatagramEcho -> HeapPin.Pinned(69.0)
        // The lent write's pin, which a send that joins the open chunk stays under; re-pinned when alpha04 measures it.
        CoreGate.ValueSend -> HeapPin.Pinned(14.0)
        // Nothing per copy; the pin leaves the process's idle threads 100 objects a round, below one object per copy.
        CoreGate.IndexedCopy -> HeapPin.Pinned(0.05)
        // Measured 53.4 objects per echo and 1300 per 32 pipelined (macOS arm64, 2026-12-04); not pinned until the
        // owner sets them against the JVM's byte pins.
        CoreGate.FrameEcho, CoreGate.FrameEchoesPipelined -> HeapPin.NotPinned
    }
