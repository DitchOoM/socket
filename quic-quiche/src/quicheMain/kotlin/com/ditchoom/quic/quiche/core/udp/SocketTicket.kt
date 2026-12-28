package com.ditchoom.quic.quiche.core.udp

import kotlin.jvm.JvmInline

/**
 * Which socket a datagram leaves from or arrived on, and what a message about that socket names. The socket a
 * connection or a server opens on holds [FIRST]. A client's loop names each socket it opens beside the carrying one
 * [next]. A ticket names one socket for good: once that socket is closed, a message naming it is a no-op and a datagram
 * tagged with it goes nowhere.
 */
@JvmInline
internal value class SocketTicket(
    val value: Int,
) {
    /** A client's next socket. */
    fun next(): SocketTicket = SocketTicket(value + 1)

    companion object {
        val FIRST = SocketTicket(0)
    }
}
