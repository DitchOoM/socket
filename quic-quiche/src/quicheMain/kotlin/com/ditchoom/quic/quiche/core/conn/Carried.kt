@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The socket that carries a client's connection: its [ticket], the address it is bound to ([local]), its [network], and
 * whether it is [pin]ned to that network (a standby link's socket) or on the default route; how a second socket beside
 * it is pinned, [beside] (on the default route when there is none); and how many of the standby link's let-gos the
 * connection has taken ([unpins]).
 */
@SingleOwner(owner = "conn/Carried.kt")
internal class Carried(
    val ticket: SocketTicket,
    val local: PeerKey,
    val network: NetworkId,
    val pin: SocketPin = SocketPin.Default,
    val beside: SocketPin = SocketPin.Default,
    val unpins: Long = 0L,
)

/**
 * Which socket carries a client's connection: written on the loop each time a socket starts carrying (the connect, a
 * promotion, a reopen on another network) or a second socket beside it changes its pin, and by the thread inside the
 * connection, which may be a caller's, when it takes a let-go of its standby link. A reading is replaced whole, each
 * writer keeping what the other one says, and read by the network feed, which each write wakes. The feed holds no copy
 * of where the socket is.
 */
@Published
internal class CarriedCell(
    private val wake: FeedWake,
    first: Carried,
) {
    private val now = AtomicReference(first)

    fun read(): Carried = now.load()

    /** Socket [ticket], bound to [local], on [network] and pinned as [pin] says, carries, a second beside it pinned as [beside]. */
    fun carries(
        ticket: SocketTicket,
        local: PeerKey,
        network: NetworkId,
        pin: SocketPin,
        beside: SocketPin,
    ) {
        change { Carried(ticket, local, network, pin, beside, it.unpins) }
    }

    /** The connection took one more let-go of its standby link: every move onto it not yet carrying is given up. */
    fun unpinned() = change { Carried(it.ticket, it.local, it.network, it.pin, it.beside, it.unpins + 1) }

    private inline fun change(next: (Carried) -> Carried) {
        while (true) {
            val was = now.load()
            if (now.compareAndSet(was, next(was))) break
        }
        wake.poke()
    }
}
