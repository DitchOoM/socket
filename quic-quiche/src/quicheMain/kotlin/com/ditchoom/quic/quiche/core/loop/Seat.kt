package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Poller
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.udp.SocketPin

/**
 * Where an endpoint keeps which of its sockets carries: the loop's one record of it. Its kind is fixed by the route: a
 * client's ([OfClient]) holds a [Carriage], a server's ([OfServer]) a [Carriage.Single] for its listener, which has no
 * state with a socket beside it. Each one's `take` is the only place its state is written. The loop thread only.
 */
internal sealed interface Seat {
    /**
     * A client's: its carrying socket and those its moves open beside it, stepped by [Carriage.on]. Each step that leaves
     * another socket carrying, or the same one held on another network, publishes it to the [route]'s cell, once,
     * while its connection runs: past the close point nothing reads where it went.
     */
    @LoopOnly
    class OfClient(
        private val route: Route.Fixed,
    ) : Seat {
        private val carried: CarriedCell = route.carried
        var carriage: Carriage = Carriage.Unplaced
            private set

        /** Takes [event]'s step on [endpoint]'s sockets through [io], [poller] and the loop's slots, [seats]. */
        fun take(
            event: CarriageEvent,
            io: CarriageIo,
            poller: Poller,
            seats: Loop,
            endpoint: Endpoint,
        ): Step<Carriage> {
            val was = carriage
            val step = was.on(event, io, poller, seats, endpoint)
            carriage = step.nextOr(was)
            publish(was, carriage)
            return step
        }

        /**
         * Publishes the socket [now] carries on, and how the one of its move is pinned, unless [was] carried on it with that
         * pinned alike: a promoted one at its own address.
         */
        private fun publish(
            was: Carriage,
            now: Carriage,
        ) {
            val held =
                when (val on = now.carryingNow()) {
                    is Carrying.None -> return
                    is Held -> on
                }
            val beside = now.besidePin()
            if ((held === was.carryingNow() && beside === was.besidePin()) || !route.runs()) return
            val local = was.probedAt(held, carried.read().local)
            carried.carries(held.ticket, local, held.network, held.pin, beside)
        }
    }

    /** A server's: its listener, stepped by [Carriage.Single.held]. It is one any-peer socket: no socket beside it. */
    @LoopOnly
    class OfServer : Seat {
        var held: Carriage.Single = Carriage.Unplaced
            private set

        /** Takes [event]'s step on the listener polled as [token], through [io] and [poller]. */
        fun take(
            event: SocketEvent,
            io: CarriageIo,
            poller: Poller,
            token: Int,
        ): Step<Carriage.Single> = held.held(event, io, poller, token).also { held = it.nextOr(held) }
    }
}

/** The state the seat holds now. */
internal fun Seat.carriage(): Carriage =
    when (this) {
        is Seat.OfClient -> carriage
        is Seat.OfServer -> held
    }

/** How the socket a move makes or has open is pinned: on the default route when there is none. */
private fun Carriage.besidePin(): SocketPin {
    for (one in beside()) {
        when (one) {
            is BesideSocket.Making, is BesideSocket.Probed -> return one.held.pin
            // One that no move is open for says nothing of where the connection goes.
            is BesideSocket.Spare, is BesideSocket.Left -> Unit
        }
    }
    return SocketPin.Default
}

/** Where [held] is bound, if it was an open socket beside the carrying one here; else [otherwise]. */
private fun Carriage.probedAt(
    held: Held,
    otherwise: PeerKey,
): PeerKey {
    for (one in beside()) if (one is BesideSocket.Open && one.held === held) return one.at
    return otherwise
}

/** The state a step leaves: its next one, or [now] when nothing changed. */
private fun <C : Carriage> Step<C>.nextOr(now: C): C =
    when (this) {
        is Step.Same -> now
        is Step.Moves -> next
        is Step.Ends -> next
    }
