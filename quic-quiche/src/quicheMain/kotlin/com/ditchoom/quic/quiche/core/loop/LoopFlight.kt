package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.handOffAt
import com.ditchoom.quic.quiche.core.observe.sendGateAt
import com.ditchoom.trace.TraceEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A loop's own flight recorder: each wait's wake, and each datagram the loop handed a socket and the socket's answer,
 * with the send gate's moves. Times count from [origin], the loop's clock when it was made.
 */
@LoopOnly
internal class LoopFlight(
    private val origin: Nanos,
    capacity: Int = LOOP_RECORDS,
) {
    val ring = FlightRing(capacity)

    /** Every record the ring still holds, oldest first, as trace lines. */
    fun events(): List<TraceEvent> {
        val events = ArrayList<TraceEvent>(ring.size)
        for (i in 0 until ring.size) {
            val at = (ring.nanosAt(i) - origin.value).nanoseconds
            when (ring.kindAt(i)) {
                FlightKind.HandOff -> events += ring.handOffAt(i, at)
                FlightKind.SendGate -> events += ring.sendGateAt(i, at)
                FlightKind.Wake -> events += wakeAt(i, at)
                FlightKind.DatagramIn, FlightKind.DatagramOut, FlightKind.TimerArm, FlightKind.TimerFire, FlightKind.OpSubmit,
                FlightKind.OpPark, FlightKind.OpWake, FlightKind.OpResume, FlightKind.OpComplete, FlightKind.OpEnd,
                FlightKind.NetworkEvent, FlightKind.QuichePathEvent, FlightKind.ConnEnd, FlightKind.DatagramDropped,
                FlightKind.PacingClockMismatch, FlightKind.StreamWrite, FlightKind.CloseAsked, FlightKind.PassEnded, FlightKind.IdIssued,
                FlightKind.CloseOwed, FlightKind.CloseOwedSplit, FlightKind.CloseAcks, FlightKind.CloseAcksCounts,
                FlightKind.HandlerHeld, FlightKind.HandlerMoved, FlightKind.DriverCall,
                -> Unit
            }
        }
        return events
    }

    private fun wakeAt(
        i: Int,
        at: Duration,
    ) = TraceEvent.Wake(at, WakeCause.entries[ring.subAt(i)].name, (ring.nanosAt(i) - ring.aAt(i)).nanoseconds)
}

/** A loop's records: about a thousand sends and wakes, 32 KiB. */
private const val LOOP_RECORDS = 1024
