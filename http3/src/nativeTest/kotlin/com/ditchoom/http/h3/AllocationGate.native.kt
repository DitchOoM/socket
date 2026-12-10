package com.ditchoom.http.h3

import com.ditchoom.quic.quiche.allocation.HeapCount
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.allocation.countHeap

/**
 * The collector's heap account ([countHeap]): objects the whole process allocated per operation. Reported only: its unit
 * (objects, whole process) has no JVM pin (bytes, one thread) to set it against yet, so nothing is pinned.
 */
internal fun platformAllocationGate(): AllocationGate = HeapAccountGate

private object HeapAccountGate : AllocationGate {
    override suspend fun check(
        gate: Http3Gate,
        rig: Rig,
    ) {
        when (val counted = countHeap(gate.label, rig)) {
            is HeapCount.DebugBinary ->
                println(
                    "SKIPPED-VACUOUS: ${gate.label}: a debug binary is not the code that ships " +
                        "(nativeAllocationGate runs the release one)",
                )
            is HeapCount.Counted ->
                println(
                    "[allocation gate] ${gate.label}: process ${counted.objects} objects/op (not pinned), heap growth by " +
                        "pages ${counted.pageBytes} B/op, ${counted.nanos} ns/op, ${rig.ops} ops x ${counted.rounds} rounds " +
                        "(${counted.interrupted} windows interrupted)",
                )
        }
    }
}
