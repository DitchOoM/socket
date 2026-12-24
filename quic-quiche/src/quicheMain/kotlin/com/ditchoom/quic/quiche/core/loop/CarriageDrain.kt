package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Poller
import com.ditchoom.quic.quiche.core.conn.LeftEnd

// A landed move's left socket: read, never written, until an event ends it, so what the peer had in flight to it arrives.
// Its transitions; every other state's are in CarriageSteps.kt.

/**
 * The second socket carries from now on, polled as the endpoint's token; the one it leaves keeps this move's slot,
 * [Carriage.Two.token], and is read until an event ends it, or closed at once when [left] says so.
 */
@LoopOnly
internal fun Carriage.Two.landed(
    left: LeftRead,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    val polled = io.promote(poller, endpoint.token, token, left)
    return when (left) {
        is LeftRead.Kept -> Step.Moves(Carriage.Draining(beside, carrying, token), MoveFact.Promoted(beside.ticket, polled))
        is LeftRead.None -> {
            io.dropBeside(poller, seats, token)
            Step.Moves(Carriage.One(beside), MoveFact.Promoted(beside.ticket, polled))
        }
    }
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
        is SocketEvent.Rehome -> rehome(event, io, poller, seats)
        is SocketEvent.CarryingDied -> {
            io.dropBeside(poller, seats, token)
            Step.Ends(Carriage.Dead, event.end)
        }
        // The io's close closes the left socket.
        is SocketEvent.Leave -> {
            io.unseatBeside(poller, seats, token)
            left(poller, endpoint.token)
        }
        is SocketEvent.Placed -> Step.Same
    }

/**
 * A further move closes the left socket first, so the sockets stay two and the move goes now; the endpoint has read it
 * empty ([Endpoint.ask]). The connection's own closing of the left socket's ticket ends it too.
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
            closed(LeftEnd.FurtherMove, io, poller, seats, endpoint)
            Carriage.One(carrying).open(event, io, poller, seats, endpoint)
        }
        is MoveEvent.CloseSecond ->
            if (event.ticket == left.ticket) over(LeftEnd.MoveGivenUp, io, poller, seats, endpoint) else Step.Same
        is MoveEvent.Promote -> Step.Same
    }

/** The left socket ends at the close point, or when it fails. */
@LoopOnly
internal fun Carriage.Draining.drainingOn(
    event: BesideEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> =
    when (event) {
        is BesideEvent.DrainOver ->
            if (event.ticket == left.ticket) {
                // The connection is over: its end says why, and nothing more can be told.
                io.dropBeside(poller, seats, token)
                Step.Moves(Carriage.One(carrying), MoveFact.None)
            } else {
                Step.Same
            }
        is BesideEvent.BesideLost ->
            if (event.ticket == left.ticket) over(LeftEnd.SocketFailed, io, poller, seats, endpoint) else Step.Same
        is BesideEvent.Made -> Step.Same
    }

/** The left socket is closed, its slot given back, and the connection told why. */
@LoopOnly
internal fun Carriage.Draining.closed(
    why: LeftEnd,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
) {
    io.dropBeside(poller, seats, token)
    endpoint.leftClosed(left.ticket, why)
}

/** The carrying socket carries alone; the connection holds no move on the left one and is told why it closed. */
private fun Carriage.Draining.over(
    why: LeftEnd,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    closed(why, io, poller, seats, endpoint)
    return Step.Moves(Carriage.One(carrying), MoveFact.None)
}

/** This drain, its carrying socket on another network. */
internal fun Carriage.Draining.carryingOn(carrying: Held): Carriage.Draining = Carriage.Draining(carrying, left, token)
