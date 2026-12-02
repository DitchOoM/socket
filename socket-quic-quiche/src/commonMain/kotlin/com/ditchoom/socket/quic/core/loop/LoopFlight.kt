package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.FlightKind
import com.ditchoom.socket.quic.core.observe.FlightRing
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.handOffAt
import com.ditchoom.socket.quic.core.observe.sendGateAt
import com.ditchoom.socket.quic.core.observe.wakeAt
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.testkit.trace.TraceEvent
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
                FlightKind.Wake -> events += ring.wakeAt(i, at)
                FlightKind.DatagramIn, FlightKind.DatagramOut, FlightKind.TimerArm, FlightKind.TimerFire, FlightKind.OpSubmit,
                FlightKind.OpPark, FlightKind.OpWake, FlightKind.OpResume, FlightKind.OpComplete, FlightKind.OpEnd,
                FlightKind.NetworkEvent, FlightKind.QuichePathEvent, FlightKind.ConnEnd, FlightKind.DatagramDropped,
                FlightKind.PacingClockMismatch,
                -> Unit
            }
        }
        return events
    }
}

/** A loop's records: about a thousand sends and wakes, 32 KiB. */
private const val LOOP_RECORDS = 1024
