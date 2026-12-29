package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.conn.MoveTo
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/**
 * Every transition of a client's [Carriage]: [event] in this state makes its changes to [endpoint]'s sockets through
 * [io], [poller] and the loop's slots, [seats], and says what follows. An answer naming a ticket the state does not hold
 * is [Step.Same]. Nothing opens or promotes once the carriage is dead or left. A move and an event of a socket beside the
 * carrying one are a [Step.Kept]: neither ends the connection.
 */
@LoopOnly
internal fun Carriage.on(
    event: CarriageEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step<Carriage> =
    when (event) {
        is SocketEvent -> socketOn(event, io, poller, seats, endpoint)
        is MoveEvent -> moveOn(event, io, poller, seats, endpoint)
        is BesideEvent -> besideOn(event, io, poller, seats, endpoint)
    }

/** Every transition of a state with no socket beside the carrying one, a server's included: [event] on the socket polled as [token]. */
@LoopOnly
internal fun Carriage.Single.held(
    event: SocketEvent,
    io: CarriageIo,
    poller: Poller,
    token: Int,
): Step<Carriage.Single> =
    when (this) {
        is Carriage.Unplaced ->
            when (event) {
                is SocketEvent.Placed ->
                    Step.Moves(
                        when (event.first) {
                            is SocketOwnership.Owned -> placedOn(event.network, event.pin)
                            is SocketOwnership.Lent -> Carriage.Lent
                        },
                        MoveFact.None,
                    )
                is SocketEvent.Leave -> Step.Moves(Carriage.Left, MoveFact.None)
                is SocketEvent.Rehome, is SocketEvent.CarryingDied -> Step.Same
            }
        is Carriage.One ->
            when (event) {
                is SocketEvent.Rehome -> rehome(event, io)
                is SocketEvent.CarryingDied -> Step.Ends(Carriage.Dead, event.end)
                is SocketEvent.Leave -> left(poller, token)
                is SocketEvent.Placed -> Step.Same
            }
        // The io stops its own use of a lent socket; the caller keeps it open.
        is Carriage.Lent ->
            when (event) {
                is SocketEvent.CarryingDied -> Step.Ends(Carriage.Dead, event.end)
                is SocketEvent.Leave -> left(poller, token)
                is SocketEvent.Placed, is SocketEvent.Rehome -> Step.Same
            }
        is Carriage.Dead ->
            when (event) {
                is SocketEvent.Leave -> left(poller, token)
                is SocketEvent.Placed, is SocketEvent.Rehome, is SocketEvent.CarryingDied -> Step.Same
            }
        is Carriage.Left -> Step.Same
    }

/** An owned first socket placed on [network], pinned as [pin] says; one on no named network and no pin is the shared [ONE_FIRST]. */
private fun placedOn(
    network: NetworkId,
    pin: SocketPin,
): Carriage.One =
    when (pin) {
        is SocketPin.Network -> Carriage.One(Held(SocketTicket.FIRST, network, pin))
        is SocketPin.Default -> if (network == NetworkId.Unidentified) ONE_FIRST else Carriage.One(Held(SocketTicket.FIRST, network))
    }

private fun Carriage.socketOn(
    event: SocketEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step<Carriage> =
    when (this) {
        is Carriage.Single -> held(event, io, poller, endpoint.token)
        is Carriage.Several ->
            when (event) {
                is SocketEvent.Rehome -> rehome(event, io, poller, seats)
                is SocketEvent.CarryingDied -> {
                    for (one in beside) io.drop(poller, seats, one)
                    Step.Ends(Carriage.Dead, event.end)
                }
                // The io's close closes the sockets, one being made too.
                is SocketEvent.Leave -> {
                    for (one in beside) io.unseat(poller, seats, one)
                    left(poller, endpoint.token)
                }
                is SocketEvent.Placed -> Step.Same
            }
    }

/** The carrying socket, polled as [token], leaves the poller for good; the io's close closes every socket it holds. */
internal fun left(
    poller: Poller,
    token: Int,
): Step.Moves<Carriage.Left> {
    poller.remove(token)
    return Step.Moves(Carriage.Left, MoveFact.None)
}

private fun Carriage.moveOn(
    event: MoveEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> =
    when (this) {
        is Carriage.Owned ->
            when (event) {
                is MoveEvent.OpenBeside -> {
                    for (one in beside) roomFrom(one, io, poller, seats, endpoint)
                    Carriage.One(carrying).open(event, io, poller, seats, endpoint)
                }
                is MoveEvent.Promote ->
                    naming(event.ticket) {
                        when (it) {
                            is BesideSocket.Open -> landed(it, event.left, io, poller, seats, endpoint)
                            is BesideSocket.Making, is BesideSocket.Left -> Step.Same
                        }
                    }
                is MoveEvent.KeepBeside ->
                    naming(event.ticket) {
                        when (it) {
                            is BesideSocket.Probed ->
                                Step.Moves(
                                    owned(carrying, beside - it + BesideSocket.Spare(it.held, it.token, it.input, it.at)),
                                    MoveFact.None,
                                )
                            is BesideSocket.Making, is BesideSocket.Spare, is BesideSocket.Left -> Step.Same
                        }
                    }
                is MoveEvent.CloseBeside ->
                    naming(event.ticket) {
                        over(it, LeftEnd.MoveGivenUp, MoveFact.None, io, poller, seats, endpoint)
                    }
            }
        is Carriage.Lent ->
            when (event) {
                is MoveEvent.OpenBeside -> Step.Moves(this, MoveFact.Refused(event.ticket, MoveRefusal.SocketLent))
                is MoveEvent.Promote, is MoveEvent.KeepBeside, is MoveEvent.CloseBeside -> Step.Same
            }
        is Carriage.Unplaced, is Carriage.Dead, is Carriage.Left -> Step.Same
    }

private fun Carriage.besideOn(
    event: BesideEvent,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> =
    when (this) {
        is Carriage.Several ->
            when (event) {
                is BesideEvent.Made -> made(io, poller, seats, endpoint)
                is BesideEvent.BesideLost -> naming(event.ticket) { over(it, LeftEnd.SocketFailed, it.lost(), io, poller, seats, endpoint) }
                is BesideEvent.DrainOver ->
                    naming(event.ticket) {
                        when (it) {
                            // The connection is over: its end says why, and nothing more can be told.
                            is BesideSocket.Left -> {
                                io.drop(poller, seats, it)
                                Step.Moves(without(it), MoveFact.None)
                            }
                            is BesideSocket.Making, is BesideSocket.Open -> Step.Same
                        }
                    }
            }
        is Carriage.Single -> Step.Same
    }

/** What [step] says of the socket beside the carrying one that [ticket] names; a ticket nothing here holds changes nothing. */
private inline fun Carriage.Owned.naming(
    ticket: SocketTicket,
    step: (BesideSocket) -> Step.Kept<Carriage>,
): Step.Kept<Carriage> {
    for (one in beside) if (one.held.ticket == ticket) return step(one)
    return Step.Same
}

internal fun Carriage.Owned.without(gone: BesideSocket): Carriage = owned(carrying, beside - gone)

/** Sockets of the loop's own: [carrying] alone when nothing is [beside] it. */
private fun owned(
    carrying: Held,
    beside: List<BesideSocket>,
): Carriage = if (beside.isEmpty()) Carriage.One(carrying) else Carriage.Several(carrying, beside)

/** What the connection hears when this socket failed; of a left one [Endpoint.leftClosed] tells. */
private fun BesideSocket.lost(): MoveFact =
    when (this) {
        is BesideSocket.Making -> MoveFact.Refused(held.ticket, MoveRefusal.Unopened)
        is BesideSocket.Open -> MoveFact.BesideLost(held.ticket)
        is BesideSocket.Left -> MoveFact.None
    }

/** [one] makes room for a further move. A left socket was read empty before ([Endpoint.ask]), and the connection is told why it closed. */
private fun roomFrom(
    one: BesideSocket,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
) {
    io.drop(poller, seats, one)
    if (one is BesideSocket.Left) endpoint.leftClosed(one.held.ticket, LeftEnd.FurtherMove)
}

/** [one] is closed, its slot given back, and the connection told [fact]; of a left socket it is told [why] it closed. */
private fun Carriage.Owned.over(
    one: BesideSocket,
    why: LeftEnd,
    fact: MoveFact,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    io.drop(poller, seats, one)
    if (one is BesideSocket.Left) endpoint.leftClosed(one.held.ticket, why)
    return Step.Moves(without(one), fact)
}

/**
 * [to] carries from now on, polled as the endpoint's token; the one it leaves takes [to]'s slot and is read until an event ends it, or
 * closed at once when [left] says so.
 */
private fun Carriage.Owned.landed(
    to: BesideSocket.Open,
    left: LeftRead,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    val leaving =
        when (left) {
            is LeftRead.Spare -> BesideSocket.Spare(carrying, to.token, SocketInput(), left.at)
            is LeftRead.Kept, is LeftRead.None -> BesideSocket.Left(carrying, to.token)
        }
    val polled = io.promote(poller, endpoint.token, leaving, to, left)
    val fact = MoveFact.Promoted(to.held.ticket, polled)
    return when (left) {
        is LeftRead.Kept, is LeftRead.Spare -> Step.Moves(owned(to.held, beside - to + leaving), fact)
        is LeftRead.None -> {
            io.drop(poller, seats, leaving)
            Step.Moves(owned(to.held, beside - to), fact)
        }
    }
}

/**
 * A socket is opened on the address [ask] names beside the carrying one, held on the network the ask named, or
 * the move is refused, typed.
 */
private fun Carriage.One.open(
    ask: MoveEvent.OpenBeside,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    val making = BesideSocket.Making(Held(ask.ticket, ask.network, ask.pin), ask.prior)
    return opened(io.open(ask.bind, ask.ticket, ask.pin), making, io, poller, seats, endpoint) {
        Step.Moves(Carriage.Several(carrying, listOf(making)), MoveFact.None)
    }
}

/** The pass's look at the sockets being made: the first that is ready, or refused, is told as an open tells it; another waits a pass. */
private fun Carriage.Several.made(
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    // Looked at each pass: it allocates nothing.
    for (i in beside.indices) {
        val one = beside[i]
        if (one is BesideSocket.Making) {
            val step = opened(io.settle(one.held.ticket), one, io, poller, seats, endpoint) { Step.Same }
            if (step !is Step.Same) return step
        }
    }
    return Step.Same
}

/** What follows when the io said [answer] of [making]; [arriving] while it is still made. */
private inline fun Carriage.Owned.opened(
    answer: Beside,
    making: BesideSocket.Making,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
    arriving: () -> Step.Kept<Carriage>,
): Step.Kept<Carriage> =
    when (answer) {
        is Beside.Opened -> seat(making, answer.local, io, poller, seats, endpoint)
        is Beside.Arriving -> arriving()
        is Beside.Refused -> refused(making, MoveRefusal.Unopened)
        is Beside.Unsupported -> refused(making, MoveRefusal.NoSecond)
        is Beside.Unpinnable -> refused(making, MoveRefusal.Unpinnable)
    }

private fun Carriage.Owned.refused(
    making: BesideSocket.Making,
    why: MoveRefusal,
): Step.Kept<Carriage> = Step.Moves(without(making), MoveFact.Refused(making.held.ticket, why))

/**
 * [making] is open at [local]: it is seated, and the connection told it moved. One the poller refuses would never
 * be heard: it is closed, its slot given back, and the move refused as if it had not opened.
 */
private fun Carriage.Owned.seat(
    making: BesideSocket.Making,
    local: PeerKey,
    io: CarriageIo,
    poller: Poller,
    seats: Loop,
    endpoint: Endpoint,
): Step.Kept<Carriage> {
    val open = BesideSocket.Probed(making.held, seats.seat(LoopSlot.Beside(endpoint)), SocketInput(), local)
    return when (io.watch(poller, open)) {
        PollerAnswer.Taken ->
            Step.Moves(owned(carrying, beside - making + open), MoveFact.Moved(MoveTo(local, making.prior, making.held.ticket)))
        is PollerAnswer.Refused -> {
            io.drop(poller, seats, open)
            refused(making, MoveRefusal.Unopened)
        }
    }
}
