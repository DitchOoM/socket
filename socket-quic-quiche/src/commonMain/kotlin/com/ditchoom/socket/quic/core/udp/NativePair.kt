package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey

/**
 * A client's sockets as senders read them, in one reading: the carrying one's ticket, family and cell, and the second
 * beside it while a move is open, or the one a landed move left while it drains. A promotion publishes the second's cell
 * as the carrying one with its ticket, so no sender can pair one socket's ticket with the other's descriptor.
 */
internal sealed interface NativePair {
    /** [family] is 4 or 6: the carrying socket's, which an IPv4 target on an IPv6 socket is mapped into. */
    class One(
        val carrying: SocketTicket,
        val family: Int,
        val cell: DescriptorCell,
    ) : NativePair

    class Two(
        val carrying: SocketTicket,
        val family: Int,
        val cell: DescriptorCell,
        val second: SecondDescriptor,
    ) : NativePair

    /** [left] is read, never written: a datagram for its ticket goes nowhere. */
    class Draining(
        val carrying: SocketTicket,
        val family: Int,
        val cell: DescriptorCell,
        val left: SecondDescriptor,
    ) : NativePair
}

/** The carrying socket's cell. */
internal fun NativePair.cell(): DescriptorCell =
    when (this) {
        is NativePair.One -> cell
        is NativePair.Two -> cell
        is NativePair.Draining -> cell
    }

/** The carrying socket's ticket. */
internal fun NativePair.carrying(): SocketTicket =
    when (this) {
        is NativePair.One -> carrying
        is NativePair.Two -> carrying
        is NativePair.Draining -> carrying
    }

/** The carrying socket's family. */
internal fun NativePair.family(): Int =
    when (this) {
        is NativePair.One -> family
        is NativePair.Two -> family
        is NativePair.Draining -> family
    }

/**
 * A descriptor beside the carrying one, opened for a move or left by one: its ticket, cell, local address, family,
 * options and network.
 */
internal class SecondDescriptor(
    val ticket: SocketTicket,
    val cell: DescriptorCell,
    val local: PathKey,
    val family: Int,
    val options: AppliedOptions,
    val network: NativeNetwork,
) : ReceiveOn

/** The network [spec] holds, as `qnet` reads it: 0 is the default route. */
internal fun networkAt(spec: NativeBytes): NativeNetwork =
    when (val handle = spec.longAt(SpecLayout.NET)) {
        0L -> NativeNetwork.Default
        else -> NativeNetwork.Pinned(handle)
    }
