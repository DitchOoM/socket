package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.ready.Poller
import com.ditchoom.socket.quic.core.udp.SocketTicket
import kotlinx.coroutines.Runnable

// A landed move's left socket: read, never written, for a bounded drain, so what the peer had in flight to it arrives.
// Its transitions; every other state's are in CarriageSteps.kt.

/**
 * The second socket carries from now on, polled as the endpoint's token; the one it leaves keeps this move's slot,
 * [Carriage.Two.token], and is read for the span [left] gives, or closed at once when it gives none.
 */
@LoopOnly
internal fun Carriage.Two.landed(
    left: LeftRead,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    io.promote(poller, endpoint.token, token)
    return when (left) {
        is LeftRead.For -> {
            val bound = seats.port.arm(seats.clock.now() + left.span.nanos, DrainBound(seats, endpoint, carrying.ticket))
            Step.Moves(Carriage.Draining(beside, carrying, token, bound), MoveFact.Promoted(beside.ticket))
        }
        is LeftRead.None -> {
            io.dropBeside(poller, seats, token)
            Step.Moves(Carriage.One(beside), MoveFact.Promoted(beside.ticket))
        }
    }
}

/** Fires on the loop when a drain's bound passes: the left socket [ticket] names is closed, if it still drains. */
private class DrainBound(
    private val loop: Loop,
    private val endpoint: Endpoint,
    private val ticket: SocketTicket,
) : Runnable {
    override fun run() = endpoint.ask(BesideEvent.DrainOver(ticket), loop.poller, loop)
}

/**
 * What happens to the carrying socket while the left one drains: it dies, or the endpoint leaves, and the left one goes
 * with it; a rehome is the carrying socket's alone ([rehome]).
 */
@LoopOnly
internal fun Carriage.Draining.drainingOn(
    event: SocketEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step<Carriage> =
    when (event) {
        is SocketEvent.Rehome -> rehome(event, io, poller, seats, endpoint.token)
        is SocketEvent.CarryingDied -> {
            drained(io, poller, seats)
            Step.Ends(Carriage.Dead, event.end)
        }
        // The io's close closes the left socket.
        is SocketEvent.Leave -> {
            bound.disarm()
            io.unseatBeside(poller, seats, token)
            left(poller, endpoint.token)
        }
        is SocketEvent.Placed -> Step.Same
    }

/**
 * A new move ends the drain first, so the sockets stay two and the move goes now, not a bound later; the left socket's
 * own ticket closed ends it too.
 */
@LoopOnly
internal fun Carriage.Draining.drainingOn(
    event: MoveEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> =
    when (event) {
        is MoveEvent.OpenBeside -> {
            drained(io, poller, seats)
            Carriage.One(carrying).open(event, io, poller, seats, endpoint)
        }
        is MoveEvent.CloseSecond -> if (event.ticket == left.ticket) over(io, poller, seats) else Step.Same
        is MoveEvent.Promote -> Step.Same
    }

/** The drain ends at its bound, at the close point, or when the left socket fails. */
@LoopOnly
internal fun Carriage.Draining.drainingOn(
    event: BesideEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step.Kept<Carriage> =
    when (event) {
        is BesideEvent.DrainOver -> if (event.ticket == left.ticket) over(io, poller, seats) else Step.Same
        is BesideEvent.BesideLost -> if (event.ticket == left.ticket) over(io, poller, seats) else Step.Same
        is BesideEvent.Made -> Step.Same
    }

/** The left socket is closed, its slot given back, and its bound disarmed. */
@LoopOnly
internal fun Carriage.Draining.drained(
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
) {
    bound.disarm()
    io.dropBeside(poller, seats, token)
}

/** The carrying socket carries alone; the connection holds no move on the left one and is told nothing. */
private fun Carriage.Draining.over(
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
): Step.Kept<Carriage> {
    drained(io, poller, seats)
    return Step.Moves(Carriage.One(carrying), MoveFact.None)
}

/** This drain, its carrying socket on another network or reopened there. */
internal fun Carriage.Draining.carryingOn(carrying: Held): Carriage.Draining = Carriage.Draining(carrying, left, token, bound)
