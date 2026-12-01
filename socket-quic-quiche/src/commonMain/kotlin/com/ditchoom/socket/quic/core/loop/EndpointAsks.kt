package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.ready.Poller
import com.ditchoom.socket.quic.core.time.Span
import com.ditchoom.socket.quic.core.udp.SocketTicket

// What a client's connection asks of its endpoint's sockets, and the drain's bound: each one step of its carriage.

/** A client's connection wants the second socket [ask] names. */
@LoopOnly
internal fun Endpoint.move(
    poller: Poller,
    seats: Loop,
    ask: MoveEvent.OpenBeside,
) = step(ask, poller, seats)

/**
 * The second socket [ticket] names carries from now on, polled as this endpoint's token, and the connection is told; the
 * one it leaves is read for [drain].
 */
@LoopOnly
internal fun Endpoint.promote(
    poller: Poller,
    seats: Loop,
    ticket: SocketTicket,
    drain: Span,
) = step(MoveEvent.Promote(ticket, drain), poller, seats)

/** The drain of the left socket [ticket] names passed its bound; a ticket no longer draining is a no-op. */
@LoopOnly
internal fun Endpoint.drainOver(
    poller: Poller,
    seats: Loop,
    ticket: SocketTicket,
) = step(BesideEvent.DrainOver(ticket), poller, seats)

/** The second socket [ticket] names is closed, open or still being made. */
@LoopOnly
internal fun Endpoint.closeSecond(
    poller: Poller,
    seats: Loop,
    ticket: SocketTicket,
) = step(MoveEvent.CloseSecond(ticket), poller, seats)
