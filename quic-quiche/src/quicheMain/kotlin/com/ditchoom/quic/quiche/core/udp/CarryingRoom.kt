package com.ditchoom.quic.quiche.core.udp

import kotlin.jvm.JvmInline

/**
 * Whether datagrams of a client wait for room on the socket that carries it, and which socket that is. While they do, quiche is asked for nothing
 * more that leaves from there: what it has not written it still decides, with the newest acknowledgement and the probes that are due then.
 */
@JvmInline
internal value class CarryingRoom private constructor(
    private val raw: Int,
) {
    inline fun <R> fold(
        open: () -> R,
        waits: (on: SocketTicket) -> R,
    ): R = if (this == Open) open() else waits(ticket())

    fun ticket(): SocketTicket = ticketOf(raw)

    companion object {
        val Open = CarryingRoom(0)

        fun waitsOn(socket: SocketTicket) = CarryingRoom(named(socket))
    }
}

/** What [EndpointLinks.sendBesides] did with a batch: nothing, where there is one socket only, or sent all but the datagrams of the one that carries. */
@JvmInline
internal value class Besides private constructor(
    private val raw: Int,
) {
    inline fun fold(
        oneSocket: () -> Unit,
        sentAllBut: (carrying: SocketTicket) -> Unit,
    ) = if (this == OneSocket) oneSocket() else sentAllBut(ticket())

    fun ticket(): SocketTicket = ticketOf(raw)

    companion object {
        val OneSocket = Besides(0)

        fun sentAllBut(carrying: SocketTicket) = Besides(named(carrying))
    }
}

/** A socket named in one number, which says by its lowest bit that it names one: zero names none. */
private fun named(socket: SocketTicket): Int = (socket.value shl 1) or 1

private fun ticketOf(named: Int): SocketTicket = SocketTicket(named shr 1)
