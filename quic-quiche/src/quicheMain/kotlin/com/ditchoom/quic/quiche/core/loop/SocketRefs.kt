package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** What a poller watches for an endpoint's sockets: the carrying one's handle, whichever carries, and the one [of] a ticket's. */
internal class SocketRefs(
    val carrying: SocketRef,
    /** By [SocketTicket.value]. */
    private val named: (Int) -> SocketRef,
) {
    fun of(ticket: SocketTicket): SocketRef = named(ticket.value)
}
