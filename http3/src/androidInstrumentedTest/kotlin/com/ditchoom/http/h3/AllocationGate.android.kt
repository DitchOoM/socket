package com.ditchoom.http.h3

import android.util.Log
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.allocation.countOnArt

/**
 * ART's allocation counter ([countOnArt]): the caller's thread and the whole process, per operation. Reported only: no
 * device has measured these gates yet, so nothing is pinned (alpha04 measures them on devices after alpha03).
 */
internal fun platformAllocationGate(): AllocationGate = ArtAllocationGate

private object ArtAllocationGate : AllocationGate {
    override suspend fun check(
        gate: Http3Gate,
        rig: Rig,
    ) {
        val counted = countOnArt(rig)
        val line =
            "[allocation gate] ${gate.label}: caller ${counted.caller} B/op, process ${counted.process} B/op, " +
                "${counted.nanos} ns/op, ${rig.ops} ops x ${counted.rounds} rounds, not pinned: no device has measured it"
        Log.i("AllocationGate", line)
        println(line)
    }
}
