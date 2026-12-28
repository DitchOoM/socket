@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.quic.AckInClose
import com.ditchoom.quic.OwedMoment
import com.ditchoom.quic.PacketNumbers
import com.ditchoom.quic.quiche.core.observe.CloseSpace
import com.ditchoom.quic.quiche.core.observe.DriverCall
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.sendAt
import com.ditchoom.quic.quiche.core.path.AtLimit
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.PathMark
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.time.Duration

/** The trace's [TraceEvent.Error.type] for a [PacingClockMismatch]: its qualified name. */
private const val PACING_MISMATCH_TYPE = "com.ditchoom.quic.quiche.core.conn.PacingClockMismatch"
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

/** Record [i], a write the driver handed quiche ([com.ditchoom.quic.quiche.core.observe.DriverActions]), at [at]. */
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

/** Record [i], a call of [DriverCall], at [at]. */
internal fun FlightRing.driverCallAt(
    i: Int,
    at: Duration,
) = TraceEvent.DriverCall(at, DriverCall.entries[subAt(i)].name, localAt(i), aAt(i), bAt(i))

/**
 * Emits record [i], a stream's account ([com.ditchoom.quic.quiche.core.observe.DriverActions.owed]), with the record after it,
 * which completes it, as one line at [at]; a ring that no longer holds the second half emits none.
 */
internal fun FlightRing.emitOwed(
    i: Int,
    at: Duration,
    emit: TraceSink,
) {
    if (i + 1 < size && kindAt(i + 1) == FlightKind.CloseOwedSplit) {
        emit.emit(TraceEvent.StreamOwed(at, OwedMoment.entries[subAt(i)].name, aAt(i), bAt(i), aAt(i + 1), bAt(i + 1)))
    }
}

/** Emits record [i], a close's acknowledgement state, with the record after it, as one line at [at]; none when the ring lost the second half. */
internal fun FlightRing.emitAcks(
    i: Int,
    at: Duration,
    emit: TraceSink,
) {
    if (i + 1 < size && kindAt(i + 1) == FlightKind.CloseAcksCounts) {
        emit.emit(
            TraceEvent.AcksAtClose(
                at,
                AckInClose.entries[subAt(i)].name,
                PacketNumbers.NotVisible.toString(),
                aAt(i),
                bAt(i),
                aAt(i + 1),
                bAt(i + 1),
            ),
        )
    }
}

/** Whether record [i] is the first of two that make one line. */
internal fun FlightRing.isFirstHalf(i: Int): Boolean = kindAt(i) == FlightKind.CloseOwed || kindAt(i) == FlightKind.CloseAcks

/** A connection's end as its trace says it: not yet, or the line naming it. */
internal sealed interface EndLine {
    object Running : EndLine

    class Ended(
        val text: String,
    ) : EndLine
}

/** The trace's [TraceEvent.Error.type] for a connection's end: the public type the line describes. */
internal const val END_TYPE = "com.ditchoom.quic.QuicConnectionEnd"

/**
 * Emits record [i], of [kind], at [at], as its trace line says it: [end] names how the connection ended for its end
 * record; a datagram's line needs the arena, so [datagram] writes it. Stages of operations are written from the trail.
 */
internal inline fun FlightRing.emitLine(
    kind: FlightKind,
    i: Int,
    at: Duration,
    end: EndLine,
    emit: TraceSink,
    datagram: () -> Unit,
) {
    when (kind) {
        FlightKind.NetworkEvent -> emit.emit(TraceEvent.PathState(at, NetworkChange.entries[subAt(i)].name, LocalAddress.Unknown))
        FlightKind.TimerFire -> emit.emit(TraceEvent.TimerFired(at))
        FlightKind.QuichePathEvent -> emit.emit(TraceEvent.PathState(at, PathMark.entries[subAt(i)].name, LocalAddress.Unknown))
        FlightKind.DatagramDropped -> emit.emit(droppedAt(i, at))
        FlightKind.PacingClockMismatch -> emit.emit(mismatchAt(i, at))
        FlightKind.HandOff, FlightKind.SendGate -> emit.emit(sendAt(i, at))
        FlightKind.StreamWrite -> emit.emit(streamWriteAt(i, at))
        FlightKind.CloseAsked -> emit.emit(closeAskedAt(i, at))
        FlightKind.PassEnded -> emit.emit(passAt(i, at))
        FlightKind.IdIssued -> emit.emit(idIssuedAt(i, at))
        FlightKind.DriverCall -> emit.emit(driverCallAt(i, at))
        FlightKind.CloseOwed -> emitOwed(i, at, emit)
        FlightKind.CloseAcks -> emitAcks(i, at, emit)
        FlightKind.CloseOwedSplit, FlightKind.CloseAcksCounts -> Unit
        FlightKind.ConnEnd ->
            when (val line = end) {
                is EndLine.Ended -> emit.emit(TraceEvent.Error(at, END_TYPE, line.text))
                EndLine.Running -> Unit
            }
        FlightKind.TimerArm, FlightKind.OpSubmit, FlightKind.OpPark, FlightKind.OpWake, FlightKind.OpResume, FlightKind.OpComplete,
        FlightKind.OpEnd, FlightKind.Wake, FlightKind.HandlerHeld, FlightKind.HandlerMoved,
        -> Unit
        FlightKind.DatagramIn, FlightKind.DatagramOut -> datagram()
    }
}
