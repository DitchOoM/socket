package com.ditchoom.socket.quic.core.observe

import com.ditchoom.socket.quic.core.ready.WakeCause
import com.ditchoom.socket.testkit.trace.TraceEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Record [i] of this ring, a [FlightKind.HandOff], as its trace line at [at]. */
internal fun FlightRing.handOffAt(
    i: Int,
    at: Duration,
): TraceEvent.HandOff =
    TraceEvent.HandOff(
        at,
        lengthAt(i),
        HandOffOutcome.entries[subAt(i)].name,
        (nanosAt(i) - bAt(i)).nanoseconds,
        aAt(i).toULong().toString(HEX_RADIX).padStart(TAG_HEX, '0'),
    )

/** Record [i] of this ring, a [FlightKind.SendGate], as its trace line at [at]. */
internal fun FlightRing.sendGateAt(
    i: Int,
    at: Duration,
): TraceEvent.SendGate = TraceEvent.SendGate(at, GateState.entries[subAt(i)].name, aAt(i).toInt())

/** Record [i] of this ring, a [FlightKind.Wake], as its trace line at [at]. */
internal fun FlightRing.wakeAt(
    i: Int,
    at: Duration,
): TraceEvent.Wake = TraceEvent.Wake(at, WakeCause.entries[subAt(i)].name, (nanosAt(i) - aAt(i)).nanoseconds)

private const val HEX_RADIX = 16

/** A tag's eight bytes as hex digits. */
private const val TAG_HEX = 16
