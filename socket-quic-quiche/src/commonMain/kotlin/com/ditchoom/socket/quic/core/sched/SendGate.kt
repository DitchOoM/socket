@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.GateState
import com.ditchoom.socket.quic.core.observe.HandOffOutcome
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.udp.UdpError
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a gate's move was this caller's, or the gate stood there already. */
internal enum class GateMove { Moved, Stood }

/** A socket's send gate, moved by whichever thread's send saw the socket refuse for want of room or take again. */
@Published
internal class SendGateCell {
    private val state = AtomicReference(GateState.Open)

    /** A refusal for want of room. */
    fun close(): GateMove = if (state.compareAndSet(GateState.Open, GateState.Full)) GateMove.Moved else GateMove.Stood

    /** A datagram taken. */
    fun open(): GateMove = if (state.compareAndSet(GateState.Full, GateState.Open)) GateMove.Moved else GateMove.Stood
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
