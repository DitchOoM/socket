package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.observe.CloseSpace
import com.ditchoom.socket.quic.core.observe.FlightRing
import com.ditchoom.socket.quic.core.path.AtLimit
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.testkit.trace.TraceEvent
import kotlin.time.Duration

/** The trace's [TraceEvent.Error.type] for a [PacingClockMismatch]: its qualified name. */
private const val PACING_MISMATCH_TYPE = "com.ditchoom.socket.quic.core.conn.PacingClockMismatch"
private const val HEX_RADIX = 16
private const val HALF = 32

/** Record [i], a datagram the connection dropped, as its trace line at [at]. */
internal fun FlightRing.droppedAt(
    i: Int,
    at: Duration,
): TraceEvent.Drop {
    val id = localAt(i)
    val address = "${familyOf(id)}:${portOf(id)}:${hiOf(id).toULong().toString(HEX_RADIX)}:${loOf(id).toULong().toString(HEX_RADIX)}"
    return TraceEvent.Drop(at, DropWhy.entries[subAt(i)].type, "${lengthAt(i)} bytes, address $address")
}

/** Record [i], a pacing clock found another clock, as its trace line at [at]. */
internal fun FlightRing.mismatchAt(
    i: Int,
    at: Duration,
) = TraceEvent.Error(at, PACING_MISMATCH_TYPE, mismatchText(aAt(i)))

private fun mismatchText(offsetNanos: Long) = "the first datagram's send time was $offsetNanos ns off the loop's clock"

/** Record [i], a write the driver handed quiche ([com.ditchoom.socket.quic.core.observe.DriverActions]), at [at]. */
internal fun FlightRing.streamWriteAt(
    i: Int,
    at: Duration,
) = TraceEvent.StreamWrite(at, aAt(i), (bAt(i) ushr HALF).toInt(), bAt(i).toInt(), WriteEnd.entries[subAt(i)].name)

/** Record [i], a close the driver asked quiche for, at [at]. */
internal fun FlightRing.closeAskedAt(
    i: Int,
    at: Duration,
) = TraceEvent.CloseAsked(at, CloseSpace.entries[subAt(i)].name, aAt(i))

/** Record [i], a write-out pass ([ConnFlight.passed]), at [at]. */
internal fun FlightRing.passAt(
    i: Int,
    at: Duration,
) = TraceEvent.Pass(at, lengthAt(i), Wrote.entries[subAt(i)].name)

/** Record [i], an id of ours quiche took for the peer, at [at]. */
internal fun FlightRing.idIssuedAt(
    i: Int,
    at: Duration,
) = TraceEvent.IdIssued(at, aAt(i), AtLimit.entries[subAt(i)].name)
