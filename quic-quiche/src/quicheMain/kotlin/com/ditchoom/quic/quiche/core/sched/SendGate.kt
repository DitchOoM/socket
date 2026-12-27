@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.HandOffOutcome
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.UdpError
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
 * write; the first of them opens this gate if closed.
 */
internal fun SendGateCell.handedOff(
    batch: SendBatch,
    count: Int,
    flight: FlightRing,
    now: Long,
) {
    if (count == 0) return
    if (open() == GateMove.Moved) flight.sendGate(now, GateState.Open, batch.pending)
    for (n in 0 until count) {
        val written = batch.writtenOf(n)
        flight.handOff(maxOf(now, written), HandOffOutcome.Sent, batch.lengthOf(n), batch.tagOf(n), written)
    }
}

/** The hand-off outcome a refusal of [error] records. */
internal fun outcomeOf(error: UdpError): HandOffOutcome =
    when (error) {
        UdpError.WouldBlock -> HandOffOutcome.WouldBlock
        UdpError.MessageTooLarge -> HandOffOutcome.MessageTooLarge
        UdpError.NetworkUnreachable -> HandOffOutcome.NetworkUnreachable
        UdpError.HostUnreachable -> HandOffOutcome.HostUnreachable
        UdpError.PortUnreachable -> HandOffOutcome.PortUnreachable
        UdpError.NoBufferSpace -> HandOffOutcome.NoBufferSpace
        UdpError.PermissionDenied -> HandOffOutcome.PermissionDenied
        UdpError.SocketClosed -> HandOffOutcome.SocketClosed
        UdpError.Replaced -> HandOffOutcome.Replaced
        is UdpError.Unnamed -> HandOffOutcome.Unnamed
    }
