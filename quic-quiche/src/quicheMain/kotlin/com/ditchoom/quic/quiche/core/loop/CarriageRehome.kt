package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Poller
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.udp.Reopened
import com.ditchoom.quic.quiche.core.udp.SocketPin

// A rehome names the socket it is about and the network its address is on now. Only a socket that still carries, or a
// move's second socket, is reopened, and only on a network other than the one it is held on.

/** This move, its leaving carrying socket on the network [event] names. */
private fun Carriage.Two.leaving(event: SocketEvent.Rehome): Carriage.Two =
    Carriage.Two(Held(carrying.ticket, event.network, carrying.pin), beside, token, at)

/** How a held socket stands against the network a rehome names. */
internal enum class Stamp {
    /** It is on that network already. */
    Same,

    /** It was on no named network: it takes this one, and nothing is reopened. */
    Taken,

    /** It is on another network: it is reopened on this one. */
    Other,

    /** It is pinned to its network: a rehome changes nothing. */
    Pinned,
}

internal fun Held.against(named: NetworkId): Stamp =
    if (pin is SocketPin.Network) {
        Stamp.Pinned
    } else if (network == named) {
        Stamp.Same
    } else if (network == NetworkId.Unidentified) {
        Stamp.Taken
    } else {
        Stamp.Other
    }

/**
 * A rehome naming a socket that no longer carries reopens nothing. Read before a promotion, it may name the network the
 * [carrying] socket is on already: the connection is told it can send, as the edge told itself.
 */
private fun <C : Carriage> C.stale(
    carrying: Held,
    event: SocketEvent.Rehome,
): Step.Kept<C> =
    when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
        Stamp.Taken, Stamp.Other, Stamp.Pinned -> Step.Same
    }

/**
 * The carrying socket, polled as [token], when [event] names it. A reopen that is refused while the old socket is still open
 * ([Reopened.Kept]) ends nothing: the report was a hint, so the old socket carries on and the connection probes it. One that
 * cannot carry any more ([Reopened.Refused]) ends its connection.
 */
internal fun Carriage.One.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    token: Int,
): Step<Carriage.Single> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = Held(carrying.ticket, event.network, carrying.pin)
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(Carriage.One(now), MoveFact.OnNetwork)
        Stamp.Other ->
            when (val reopened = io.reopenCarrying(poller, token)) {
                is Reopened.SameEndpoint -> Step.Moves(Carriage.One(now), MoveFact.CarryingRehomed)
                is Reopened.Kept -> Step.Moves(this, MoveFact.CarryingKept)
                is Reopened.Refused -> reopenRefused(reopened)
            }
    }
}

/** As [Carriage.One.rehome], while a second socket is being made: a reopen that cannot carry any more closes the one being made too. */
internal fun Carriage.Opening.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    token: Int,
): Step<Carriage> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = Carriage.Opening(Held(carrying.ticket, event.network, carrying.pin), beside, prior)
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, MoveFact.OnNetwork)
        Stamp.Other ->
            when (val reopened = io.reopenCarrying(poller, token)) {
                is Reopened.SameEndpoint -> Step.Moves(now, MoveFact.CarryingRehomed)
                is Reopened.Kept -> Step.Moves(this, MoveFact.CarryingKept)
                is Reopened.Refused -> {
                    io.closeBeside()
                    reopenRefused(reopened)
                }
            }
    }
}

/**
 * As [Carriage.One.rehome], while the left socket drains: the left one is never reopened, and a carrying socket that
 * cannot carry any more closes it too. A reopen that was refused and kept leaves both as they are.
 */
internal fun Carriage.Draining.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    carryingToken: Int,
): Step<Carriage> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = carryingOn(Held(carrying.ticket, event.network, carrying.pin))
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, MoveFact.OnNetwork)
        Stamp.Other ->
            when (val reopened = io.reopenCarrying(poller, carryingToken)) {
                is Reopened.SameEndpoint -> Step.Moves(now, MoveFact.CarryingRehomed)
                is Reopened.Kept -> Step.Moves(this, MoveFact.CarryingKept)
                is Reopened.Refused -> {
                    io.dropBeside(poller, seats, token)
                    reopenRefused(reopened)
                }
            }
    }
}

/**
 * While a move is open: a rehome naming the second socket reopens it on another network, and one that cannot be
 * reopened is lost, the connection staying where it is. One naming the carrying socket, which is leaving, takes the
 * network without a reopen; the second keeps the network it was asked on.
 */
internal fun Carriage.Two.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step.Kept<Carriage> {
    if (event.ticket == carrying.ticket) {
        return when (carrying.against(event.network)) {
            Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
            Stamp.Taken, Stamp.Other -> Step.Moves(leaving(event), MoveFact.OnNetwork)
            Stamp.Pinned -> Step.Same
        }
    }
    if (event.ticket != beside.ticket) return stale(carrying, event)
    val now = Carriage.Two(carrying, Held(beside.ticket, event.network, beside.pin), token, at)
    return when (beside.against(event.network)) {
        Stamp.Same -> Step.Moves(this, MoveFact.OnNetwork)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, MoveFact.OnNetwork)
        Stamp.Other ->
            when (io.reopenBeside(poller, seats, token)) {
                is Reopened.SameEndpoint -> Step.Moves(now, MoveFact.BesideRehomed)
                is Reopened.Refused, is Reopened.Kept -> Step.Moves(Carriage.One(carrying), MoveFact.SecondLost(beside.ticket))
            }
    }
}
