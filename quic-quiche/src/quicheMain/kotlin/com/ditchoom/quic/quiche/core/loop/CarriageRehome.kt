package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Poller
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.udp.CarryingSocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.sameNetwork

// A rehome names the socket it is about and the network its address is on now. It is a hint: it reopens nothing and closes
// nothing. A carrying socket held on another network than the one named is looked at (a socket that is gone is lost, [Endpoint.rehome], or ends its
// connection, as its own failure does); the connection, told by its edge, asks for a new socket on a fresh port beside
// the old one and moves to it once its path is validated, the old socket carrying until then.

/** This move, its leaving carrying socket, on no named network so far, on the one [event] names. */
private fun Carriage.Two.leaving(event: SocketEvent.Rehome): Carriage.Two =
    Carriage.Two(Held(carrying.ticket, event.network, carrying.pin), beside, token, at)

/** How a held socket stands against the network a rehome names. */
internal enum class Stamp {
    /** It is on that network already. */
    Same,

    /** It was on no named network: it takes this one, and nothing else changes. */
    Taken,

    /** It is on another network: the connection moves to a new socket on this one. */
    Other,

    /** It is pinned to its network: a rehome changes nothing. */
    Pinned,
}

internal fun Held.against(named: NetworkId): Stamp =
    if (pin is SocketPin.Network) {
        Stamp.Pinned
    } else if (network.sameNetwork(named)) {
        Stamp.Same
    } else if (network == NetworkId.Unidentified) {
        Stamp.Taken
    } else {
        Stamp.Other
    }

/**
 * A rehome naming a socket that no longer carries changes nothing. Read before a promotion, it may name the network the
 * [carrying] socket is on already: the connection is told it can send, as the edge told itself.
 */
private fun <C : Carriage> C.stale(
    carrying: Held,
    event: SocketEvent.Rehome,
): Step.Kept<C> =
    when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Taken, Stamp.Other, Stamp.Pinned -> Step.Same
    }

/**
 * The carrying socket, when [event] names it. One held on another network is left carrying: the report is a hint, so
 * nothing is closed or replaced here, and the connection moves to a new socket beside it once its edge asks. Only a
 * socket that is gone ends its connection, as [QuicSocketFault.ReopenRefused][SocketFault.ReopenRefused].
 */
internal fun Carriage.One.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
): Step<Carriage.Single> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = Held(carrying.ticket, event.network, carrying.pin)
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(Carriage.One(now), event.fact)
        Stamp.Other ->
            when (val looked = io.carryingLook()) {
                is Look.Open -> Step.Same
                is Look.Gone -> looked.ends()
            }
    }
}

/** As [Carriage.One.rehome], while a second socket is being made: the one being made is left to its move. */
internal fun Carriage.Opening.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
): Step<Carriage> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = Carriage.Opening(Held(carrying.ticket, event.network, carrying.pin), beside, prior)
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, event.fact)
        Stamp.Other ->
            when (val looked = io.carryingLook()) {
                is Look.Open -> Step.Same
                is Look.Gone -> {
                    io.closeBeside()
                    looked.ends()
                }
            }
    }
}

/** As [Carriage.One.rehome], while the left socket drains: the left one is never looked at, and a carrying socket that is gone closes it too. */
internal fun Carriage.Draining.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step<Carriage> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    val now = carryingOn(Held(carrying.ticket, event.network, carrying.pin))
    return when (carrying.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, event.fact)
        Stamp.Other ->
            when (val looked = io.carryingLook()) {
                is Look.Open -> Step.Same
                is Look.Gone -> {
                    io.dropBeside(poller, seats, token)
                    looked.ends()
                }
            }
    }
}

/**
 * While a move is open: a rehome naming the second socket, whose address is on another network than the one it was asked
 * on, ends that move, the connection staying where it is; the edge asks again from what the network reports next. One
 * naming the carrying socket, which is leaving, gives it the network if it had none; the second keeps the network it was asked on.
 */
internal fun Carriage.Two.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step.Kept<Carriage> {
    if (event.ticket == carrying.ticket) {
        return when (carrying.against(event.network)) {
            Stamp.Same -> Step.Moves(this, event.fact)
            Stamp.Taken -> Step.Moves(leaving(event), event.fact)
            // It is where it was: were the move given up, the connection would hold a name its socket never had.
            Stamp.Other -> Step.Moves(this, event.fact)
            Stamp.Pinned -> Step.Same
        }
    }
    if (event.ticket != beside.ticket) return stale(carrying, event)
    val now = Carriage.Two(carrying, Held(beside.ticket, event.network, beside.pin), token, at)
    return when (beside.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> Step.Moves(now, event.fact)
        Stamp.Other -> {
            io.dropBeside(poller, seats, token)
            Step.Moves(Carriage.One(carrying), MoveFact.SecondLost(beside.ticket))
        }
    }
}

/** What a look at the carrying socket found. */
internal sealed interface Look {
    data object Open : Look

    /** The socket is closed: the connection cannot carry on it, and no network report changes that. */
    class Gone(
        private val thrown: Thrown,
    ) : Look {
        /** The step that ends the connection with this socket's failure; the socket stays on the poller until the endpoint leaves. */
        fun ends(): Step.Ends<Carriage.Dead> = Step.Ends(Carriage.Dead, ConnEnd.SocketFailed(SocketFault.ReopenRefused(thrown)))
    }
}

/** The carrying socket, looked at on the loop thread: open, or gone. */
internal fun CarriageIo.carryingLook(): Look =
    when (probe()) {
        SocketProbe.Open -> Look.Open
        SocketProbe.Closed -> Look.Gone(Thrown(CarryingSocketClosed()))
    }
