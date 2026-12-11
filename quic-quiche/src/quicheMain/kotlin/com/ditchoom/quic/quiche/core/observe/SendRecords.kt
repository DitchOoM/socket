package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.buffer.bytes
import com.ditchoom.transport.trace.TraceEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Record [i] of this ring, a [FlightKind.HandOff] or a [FlightKind.SendGate], as its trace line at [at]. */
internal fun FlightRing.sendAt(
    i: Int,
    at: Duration,
): TraceEvent = if (kindAt(i) == FlightKind.HandOff) handOffAt(i, at) else sendGateAt(i, at)

/** Record [i] of this ring, a [FlightKind.HandOff], as its trace line at [at]. */
internal fun FlightRing.handOffAt(
    i: Int,
    at: Duration,
): TraceEvent.HandOff =
    TraceEvent.HandOff(
        at,
        (lengthAt(i)).bytes,
        HandOffOutcome.entries[subAt(i)].name,
        (nanosAt(i) - bAt(i)).nanoseconds,
        aAt(i).toULong().toString(HEX_RADIX).padStart(TAG_HEX, '0'),
    )

/** Record [i] of this ring, a [FlightKind.SendGate], as its trace line at [at]. */
internal fun FlightRing.sendGateAt(
    i: Int,
    at: Duration,
): TraceEvent.SendGate = TraceEvent.SendGate(at, GateState.entries[subAt(i)].name, aAt(i).toInt())

private const val HEX_RADIX = 16

/** A tag's eight bytes as hex digits. */
private const val TAG_HEX = 16
