package com.ditchoom.quic.quiche.core.edge

import android.util.Log
import com.ditchoom.quic.quiche.allocation.Rig
import com.ditchoom.quic.quiche.allocation.countOnArt
import kotlin.test.assertTrue

/** ART's allocation counter ([countOnArt]): the caller's thread and the whole process, per operation, held to [artPinOf]. */
internal fun platformAllocationGate(): AllocationGate = ArtAllocationGate

private object ArtAllocationGate : AllocationGate {
    override suspend fun check(
        gate: CoreGate,
        rig: Rig,
    ) {
        val counted = countOnArt(rig)
        val line =
            "[allocation gate] ${gate.label}: caller ${counted.caller} B/op, process ${counted.process} B/op, " +
                "${counted.nanos} ns/op, ${rig.ops} ops x ${counted.rounds} rounds, " +
                when (val pin = artPinOf(gate)) {
                    is ArtPin.Pinned -> "pins caller ${pin.caller}, process ${pin.process}"
                    is ArtPin.NotMeasured -> "not pinned: no device has measured it"
                }
        Log.i(TAG, line)
        println(line)
        when (val pin = artPinOf(gate)) {
            is ArtPin.Pinned -> assertTrue(counted.caller.min <= pin.caller && counted.process.min <= pin.process, line)
            is ArtPin.NotMeasured -> Unit
        }
    }

    private const val TAG = "AllocationGate"
}

/** What an operation may allocate on ART, per operation, or that no device has measured it yet, so it is reported only. */
private sealed interface ArtPin {
    /** The min of the rounds is held to these: the caller's thread, and the process (the client's loop and the in-process server too). */
    class Pinned(
        val caller: Double,
        val process: Double,
    ) : ArtPin

    data object NotMeasured : ArtPin
}

/**
 * Measured on a Pixel 10a (Android 17) and a Realme RMX3933 (Android 16), within 5 % of each other, so both device
 * classes share one pin with a margin above the higher.
 */
private fun artPinOf(gate: CoreGate): ArtPin =
    when (gate) {
        CoreGate.OneStreamEcho -> ArtPin.Pinned(caller = 860.0, process = 2_100.0)
        CoreGate.PublicOneStreamEcho -> ArtPin.Pinned(caller = 320.0, process = 1_250.0)
        CoreGate.DatagramEcho -> ArtPin.Pinned(caller = 640.0, process = 1_450.0)
        // The lent write's pin, which a send that joins the open chunk stays under; re-pinned when alpha04 measures it.
        CoreGate.ValueSend -> ArtPin.Pinned(caller = 140.0, process = 170.0)
        // Nothing per copy; the process's pin leaves its idle threads 2 KB a round, below one object per copy.
        CoreGate.IndexedCopy -> ArtPin.Pinned(caller = 0.0, process = 1.0)
        // Added with no device to measure on (alpha04 measures them after alpha03's send path lands).
        CoreGate.FrameEcho, CoreGate.FrameEchoesPipelined -> ArtPin.NotMeasured
    }
