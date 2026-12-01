@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.observe.SingleOwner
import com.ditchoom.socket.quic.core.path.FeedWake
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.transport.NetworkId
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The socket that carries a client's connection: its [ticket], the address it is bound to ([local]), its [network], and
 * whether it is [pin]ned to that network (a standby link's socket) or on the default route.
 */
@SingleOwner(owner = "conn/Carried.kt")
internal class Carried(
    val ticket: SocketTicket,
    val local: PathKey,
    val network: NetworkId,
    val pin: SocketPin = SocketPin.Default,
)

/**
 * Which socket carries a client's connection, as its loop publishes it: written on the loop each time a socket starts
 * carrying (the connect, a promotion, a reopen on another network), a reading replaced whole, and read by the network
 * feed, which each write wakes. The feed holds no copy of where the socket is.
 */
@Published
internal class CarriedCell(
    private val wake: FeedWake,
    first: Carried,
) {
    private val now = AtomicReference(first)

    fun read(): Carried = now.load()

    /** Socket [ticket], bound to [local], on [network] and pinned as [pin] says, carries from now on. */
    fun carries(
        ticket: SocketTicket,
        local: PathKey,
        network: NetworkId,
        pin: SocketPin,
    ) {
        now.store(Carried(ticket, local, network, pin))
        wake.poke()
    }
}
