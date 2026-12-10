package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.observe.LoopOnly
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.loop.Nanos
import com.ditchoom.transport.loop.Poller

/**
 * Where an endpoint keeps which of its sockets carries: the loop's one record of it. Its kind is fixed by the route: a
 * client's ([OfClient]) holds a [Carriage], a server's ([OfServer]) a [Carriage.Single] for its listener, which has no
 * state with a second socket, and the [SocketSet] of sockets its listener holds beside itself. Each one's `take` is the only place its state is written. The loop thread only.
 */
internal sealed interface Seat {
    /**
     * A client's: its carrying socket and a second one its moves open, stepped by [Carriage.on]. Each step that leaves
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
         * Publishes the socket [now] carries on, and how its second is pinned, unless [was] carried on it with its second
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
            val local = if (was is Carriage.Two && was.beside === held) was.at else carried.read().local
            carried.carries(held.ticket, local, held.network, held.pin, beside)
        }
    }

    /**
     * A server's: its listener, stepped by [Carriage.Single.held], and the [sockets] beside it, [route]'s planner deciding
     * and [io]'s maker acting, each watched and read in [siblings]. The listener leaves only after every socket beside it
     * was retired.
     */
    @LoopOnly
    class OfServer(
        route: Route,
        io: DatagramBatchIo,
        readiness: Readiness,
    ) : Seat {
        private val sockets = SocketSet(route.planner(), io.maker(), route.serverCounts())
        private val siblings = SiblingSeats(io, route, readiness)

        var held: Carriage.Single = Carriage.Unplaced
            private set

        /** Takes [event]'s step on the listener polled as [token], through [io] and [poller]. */
        fun take(
            event: SocketEvent,
            io: CarriageIo,
            poller: Poller,
            token: Int,
        ): Step<Carriage.Single> {
            if (event is SocketEvent.Leave) sockets.leave(siblings)
            return held.held(event, io, poller, token).also { held = it.nextOr(held) }
        }

        /** The serve phase on [loop]: what the planner asks of the sockets beside the listener is done now. */
        fun plan(
            now: Nanos,
            loop: Loop,
        ) {
            siblings.on(loop)
            sockets.plan(now, siblings)
        }
    }
}

/** The serve phase's look at a server's sockets beside its listener; a client's seat has none. */
internal fun Seat.planSockets(
    now: Nanos,
    loop: Loop,
) = when (this) {
    is Seat.OfClient -> Unit
    is Seat.OfServer -> plan(now, loop)
}

/** The state the seat holds now. */
internal fun Seat.carriage(): Carriage =
    when (this) {
        is Seat.OfClient -> carriage
        is Seat.OfServer -> held
    }

/** How the second socket a carriage makes or holds is pinned: on the default route when it has none. */
private fun Carriage.besidePin(): SocketPin =
    when (this) {
        is Carriage.Opening -> beside.pin
        is Carriage.Two -> beside.pin
        is Carriage.Unplaced, is Carriage.One, is Carriage.Draining, is Carriage.Lent, is Carriage.Dead, is Carriage.Unpolled,
        is Carriage.Left,
        ->
            SocketPin.Default
    }

/** The state a step leaves: its next one, or [now] when nothing changed. */
private fun <C : Carriage> Step<C>.nextOr(now: C): C =
    when (this) {
        is Step.Same -> now
        is Step.Moves -> next
        is Step.Ends -> next
    }
