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

/** What a rehome that names a carrying socket came to. */
private sealed interface Rehomed {
    /** Nothing changes, and nobody is told. */
    data object Nothing : Rehomed

    /** It is on the network named, as [held], and the connection is told. */
    class On(
        val held: Held,
    ) : Rehomed

    class Gone(
        val look: Look.Gone,
    ) : Rehomed
}

/**
 * This carrying socket, which [event] names. One held on another network is left carrying: the report is a hint, so
 * nothing is closed or replaced here, and the connection moves to a new socket beside it once its edge asks. Only a
 * socket that is gone ends its connection, as [QuicSocketFault.ReopenRefused][SocketFault.ReopenRefused].
 */
private fun Held.rehomed(
    event: SocketEvent.Rehome,
    io: CarriageIo,
): Rehomed =
    when (against(event.network)) {
        Stamp.Same -> Rehomed.On(this)
        Stamp.Pinned -> Rehomed.Nothing
        Stamp.Taken -> Rehomed.On(Held(ticket, event.network, pin))
        Stamp.Other ->
            when (val looked = io.carryingLook()) {
                is Look.Open -> Rehomed.Nothing
                is Look.Gone -> Rehomed.Gone(looked)
            }
    }

internal fun Carriage.One.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
): Step<Carriage.Single> {
    if (event.ticket != carrying.ticket) return stale(carrying, event)
    return when (val now = carrying.rehomed(event, io)) {
        is Rehomed.Nothing -> Step.Same
        is Rehomed.On -> Step.Moves(if (now.held === carrying) this else Carriage.One(now.held), event.fact)
        is Rehomed.Gone -> now.look.ends()
    }
}

/**
 * As [Carriage.One.rehome]: the sockets beside the carrying one are never looked at, and one that is gone closes them too. While a move's
 * socket is open the carrying one is leaving, and is not looked at either: named on another network it is where it was, and were the move given
 * up, the connection would hold a name its socket never had. A rehome naming that open socket, on another network than the one it was asked on,
 * ends its move, the connection staying where it is; the edge asks again from what the network reports next.
 */
internal fun Carriage.Several.rehome(
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step<Carriage> {
    if (event.ticket == carrying.ticket) {
        if (beside.any { it is BesideSocket.Probed } && carrying.against(event.network) == Stamp.Other) return Step.Moves(this, event.fact)
        return when (val now = carrying.rehomed(event, io)) {
            is Rehomed.Nothing -> Step.Same
            is Rehomed.On -> Step.Moves(if (now.held === carrying) this else Carriage.Several(now.held, beside), event.fact)
            is Rehomed.Gone -> {
                for (one in beside) io.drop(poller, seats, one)
                now.look.ends()
            }
        }
    }
    for (one in beside) if (one is BesideSocket.Probed && one.held.ticket == event.ticket) return rehome(one, event, io, poller, seats)
    return stale(carrying, event)
}

private fun Carriage.Several.rehome(
    probed: BesideSocket.Probed,
    event: SocketEvent.Rehome,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step.Kept<Carriage> {
    val held = probed.held
    return when (held.against(event.network)) {
        Stamp.Same -> Step.Moves(this, event.fact)
        Stamp.Pinned -> Step.Same
        Stamp.Taken -> {
            val now = BesideSocket.Probed(Held(held.ticket, event.network, held.pin), probed.token, probed.input, probed.at)
            Step.Moves(Carriage.Several(carrying, beside - probed + now), event.fact)
        }
        Stamp.Other -> {
            io.drop(poller, seats, probed)
            Step.Moves(without(probed), MoveFact.BesideLost(held.ticket))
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
