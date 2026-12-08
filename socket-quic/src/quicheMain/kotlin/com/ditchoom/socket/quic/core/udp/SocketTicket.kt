package com.ditchoom.socket.quic.core.udp

import kotlin.jvm.JvmInline

/**
 * Which socket a datagram leaves from or arrived on, and what a message about that socket names. The socket a
 * connection or a server opens on holds [FIRST]. A client's loop names each socket it opens beside the carrying one
 * [next]; a server's [SocketTable] names a slot's socket by the slot's [index] and the [generation] it was published in,
 * so a ticket kept past its socket's retirement never names the socket published in that slot later. A ticket names one
 * socket for good: once that socket is closed, a message naming it is a no-op and a datagram tagged with it leaves by
 * the listener (a server) or goes nowhere (a client).
 */
@JvmInline
internal value class SocketTicket(
    val value: Int,
) {
    /** A client's next socket. */
    fun next(): SocketTicket = SocketTicket(value + 1)

    /** The [SocketTable] slot this ticket names. */
    val index: Int get() = value and INDEX_MASK

    /** How many sockets the slot held before this one. */
    val generation: Int get() = value ushr INDEX_BITS

    companion object {
        val FIRST = SocketTicket(0)

        /** Slots a [SocketTable] may have. */
        const val MAX_INDEX = 1 shl 16
        private const val INDEX_BITS = 16
        private const val INDEX_MASK = MAX_INDEX - 1

        /** The ticket of the socket published in slot [index] after [generation] others; generations wrap. */
        fun of(
            index: Int,
            generation: Int,
        ): SocketTicket = SocketTicket((generation shl INDEX_BITS) or index)
    }
}
