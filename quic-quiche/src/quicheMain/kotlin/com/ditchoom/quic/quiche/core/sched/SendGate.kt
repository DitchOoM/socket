@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.HandOffOutcome
import com.ditchoom.quic.quiche.core.udp.DatagramFault
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendFault
import com.ditchoom.quic.quiche.core.udp.SocketFault
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a gate's move was this caller's, or the gate stood there already. */
internal enum class GateMove { Moved, Stood }

/** A socket's send gate, moved by whichever thread's send saw the socket refuse for want of room or take again. */
@Published
internal class SendGateCell {
    private val state = AtomicReference(GateState.Open)

    /** Any thread: where it stands. */
    fun now(): GateState = state.load()

    /** A refusal for want of room. */
    fun close(): GateMove = if (state.compareAndSet(GateState.Open, GateState.Full)) GateMove.Moved else GateMove.Stood

    /** A datagram taken. */
    fun open(): GateMove = if (state.compareAndSet(GateState.Full, GateState.Open)) GateMove.Moved else GateMove.Stood
}

/**
 * The first [count] pending datagrams of [batch] were taken at [now], each recorded in [flight] no earlier than its
 * write; the first of them that left from the socket that carries, [on], opens this gate if closed. Another socket's says nothing of that one's room.
 */
internal fun SendGateCell.handedOff(
    batch: SendBatch,
    count: Int,
    on: SocketHealth,
    flight: FlightRing,
    now: Long,
) {
    if (count == 0) return
    if (this.now() == GateState.Full &&
        batch.holdsOf(on, count) &&
        open() == GateMove.Moved
    ) {
        flight.sendGate(now, GateState.Open, batch.pending)
    }
    for (n in 0 until count) flight.handOffOf(batch, n, HandOffOutcome.Sent, now)
}

/** Whether one of the first [count] pending datagrams left from the socket that carries, which is [on]. */
private fun SendBatch.holdsOf(
    on: SocketHealth,
    count: Int,
): Boolean =
    when (on) {
        is SocketHealth.Dead -> false
        is SocketHealth.Live -> {
            var n = 0
            while (n < count && socketOf(n) != on.ticket) n++
            n < count
        }
    }

/** What became at [now] of [batch]'s [n]th pending datagram, recorded no earlier than its write. */
internal fun FlightRing.handOffOf(
    batch: SendBatch,
    n: Int,
    outcome: HandOffOutcome,
    now: Long,
) {
    val written = batch.writtenOf(n)
    handOff(maxOf(now, written), outcome, batch.lengthOf(n), batch.tagOf(n), written)
}

/** Every datagram [batch] holds is dropped at [now]: quiche sends its own newer ones instead. */
internal fun FlightRing.overtaken(
    batch: SendBatch,
    now: Long,
) {
    for (n in 0 until batch.pending) handOffOf(batch, n, HandOffOutcome.Overtaken, now)
    batch.took(batch.pending)
}

/** The hand-off outcome a refused datagram records, for [fault], what its refusal means. */
internal fun outcomeOf(fault: SendFault): HandOffOutcome =
    when (fault) {
        is SendFault.Full -> HandOffOutcome.WouldBlock
        is SendFault.Replaced -> HandOffOutcome.Replaced
        is SendFault.Datagram ->
            when (fault.why) {
                DatagramFault.TooLarge -> HandOffOutcome.MessageTooLarge
                DatagramFault.NetworkUnreachable -> HandOffOutcome.NetworkUnreachable
                DatagramFault.HostUnreachable -> HandOffOutcome.HostUnreachable
                DatagramFault.PortUnreachable -> HandOffOutcome.PortUnreachable
                DatagramFault.NoBufferSpace -> HandOffOutcome.NoBufferSpace
                DatagramFault.PermissionDenied -> HandOffOutcome.PermissionDenied
                DatagramFault.Unnamed -> HandOffOutcome.Unnamed
            }
        is SendFault.Socket ->
            when (fault.fault) {
                is SocketFault.Closed -> HandOffOutcome.SocketClosed
                is SocketFault.Unnamed, is SocketFault.ReopenRefused, is SocketFault.MoveRefused -> HandOffOutcome.Unnamed
            }
    }
