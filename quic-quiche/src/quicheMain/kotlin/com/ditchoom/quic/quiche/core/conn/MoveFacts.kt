package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.quiche.core.path.CameBack
import com.ditchoom.quic.quiche.core.path.CarryingSocket
import com.ditchoom.quic.quiche.core.path.MoveAnswer
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Promoted
import com.ditchoom.quic.quiche.core.path.Push
import com.ditchoom.quic.quiche.core.path.SecondLoss
import com.ditchoom.quic.quiche.core.path.Served
import com.ditchoom.quic.quiche.core.path.SocketLoss
import com.ditchoom.quic.quiche.core.path.Want
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket

// What the loop and the edge tell a client's paths about its sockets: each answers inside, one fact at a time.

/**
 * Inside: a client's second socket leaves from [to]'s address. The connection probes the path from it and migrates once
 * it is validated, the carrying socket carrying until then; when the peer forbade migration it cannot follow. A socket
 * of an ask the connection no longer awaits changes nothing.
 */
internal fun ConnParts.follow(
    now: Nanos,
    to: MoveTo,
): MoveAnswer {
    val client =
        when (val paths = slots.paths) {
            is Paths.Client -> paths.paths
            is Paths.Server -> return MoveAnswer.Following
        }
    val answer = client.move(now, to.local, to.prior, to.ticket)
    val mark =
        when (answer) {
            MoveAnswer.Following, MoveAnswer.FollowingAtOnce -> PathMark.Moved
            MoveAnswer.Refused, MoveAnswer.NoUsablePath -> PathMark.Refused
            MoveAnswer.Stale -> return answer
        }
    when (answer) {
        MoveAnswer.Following, MoveAnswer.FollowingAtOnce, MoveAnswer.NoUsablePath -> network.moved()
        // The peer did not take the move: the socket stays, and is probed at once, as the report that asked for the move is a hint.
        MoveAnswer.Refused -> probeNow()
        MoveAnswer.Stale -> Unit
    }
    slots.ack.mustWrite()
    flight.path(now, mark)
    when (answer) {
        // The migration is made already: the flight and the observer say so now, and quiche writes on the new path this pass.
        MoveAnswer.FollowingAtOnce -> migratedAtOnce(now)
        MoveAnswer.Following, MoveAnswer.Refused, MoveAnswer.NoUsablePath, MoveAnswer.Stale -> Unit
    }
    pushMark(now, client.pushed())
    return answer
}

/**
 * Inside: the second socket [ticket] names is gone. The move it served ends and the connection stays where it is; a
 * landing on it migrates back, and what the lost path had in flight is resent at once.
 */
internal fun ConnParts.secondLost(
    now: Nanos,
    ticket: SocketTicket,
): SecondLoss =
    when (val paths = slots.paths) {
        is Paths.Client ->
            paths.paths.lost(now, ticket, life.view()).also {
                when (it) {
                    SecondLoss.MoveEnded, SecondLoss.NoPathBack -> flight.path(now, PathMark.SecondLost)
                    SecondLoss.MovedBack -> flight.path(now, PathMark.SecondLost).also { resendNow() }
                    SecondLoss.Stale -> Unit
                }
            }
        is Paths.Server -> SecondLoss.Stale
    }

/** Inside: the loop closed the socket a landed move left; the flight says why. */
internal fun ConnParts.leftClosed(
    now: Nanos,
    why: LeftEnd,
) = flight.path(
    now,
    when (why) {
        LeftEnd.SocketFailed -> PathMark.LeftClosedSocketFailed
        LeftEnd.FurtherMove -> PathMark.LeftClosedFurtherMove
        LeftEnd.MoveGivenUp -> PathMark.LeftClosedMoveGivenUp
    },
)

/** Inside: the loop promoted the socket [ticket] names; a landing on it settles, and the old path's flight is resent at once. */
internal fun ConnParts.promoted(
    now: Nanos,
    ticket: SocketTicket,
) = when (val paths = slots.paths) {
    is Paths.Client ->
        when (paths.paths.promoted(now, ticket)) {
            Promoted.Settled -> {
                resendNow()
                pushMark(now, paths.paths.pushed())
            }
            Promoted.Stale -> Unit
        }
    is Paths.Server -> Unit
}

/**
 * Inside: the carrying socket failed for good, as [fault] says. Another socket is asked, and the observer is told that the
 * connection has no path ([PathMark.SocketLost]); not where none can ever carry it ([SocketLoss.Final]), which ends the connection.
 */
internal fun ConnParts.socketLost(
    now: Nanos,
    fault: SocketFault,
): SocketLoss =
    when (val paths = slots.paths) {
        is Paths.Client ->
            paths.paths.socketGone(now, fault, gate()).also {
                when (it) {
                    SocketLoss.Final -> Unit
                    SocketLoss.Replacing -> flight.path(now, PathMark.SocketLost)
                    SocketLoss.CarriedOn -> {
                        flight.path(now, PathMark.SocketLost)
                        migratedAtOnce(now)
                    }
                }
            }
        is Paths.Server -> SocketLoss.Final
    }

/** Inside, past the close point: as [socketLost], with no socket asked for; a second one carries what is still to be sent. */
internal fun ConnParts.socketLostClosing(
    now: Nanos,
    fault: SocketFault,
) = when (val paths = slots.paths) {
    is Paths.Client ->
        when (paths.paths.socketGoneClosing(now, fault)) {
            SocketLoss.CarriedOn -> migratedAtOnce(now)
            SocketLoss.Replacing, SocketLoss.Final -> Unit
        }
    is Paths.Server -> Unit
}

/** quiche migrated before the new path was validated: the flight and the observer are told now, and it writes there in this pass. */
private fun ConnParts.migratedAtOnce(now: Nanos) {
    slots.ack.mustWrite()
    flight.path(now, PathMark.Migrated)
    sink.pathChanged(PathChange.NetworkSwitched)
    timer.nudge()
}

/** Inside: whether a client's carrying socket is open, or gone and why. */
internal fun ConnParts.carryingSocket(): CarryingSocket =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.carryingSocket()
        is Paths.Server -> CarryingSocket.Open
    }

/** The flight recording names what a push-out of the client's own ids came to; nothing when none was owed. */
private fun ConnParts.pushMark(
    now: Nanos,
    push: Push,
) = when (push) {
    Push.None -> Unit
    Push.Pushed -> flight.path(now, PathMark.PushedOut)
    Push.AtCapacity -> flight.path(now, PathMark.PushAtCapacity)
    Push.Refused -> flight.path(now, PathMark.PushRefused)
}

/** quiche writes now what it requeued: the probes it owes leave in this turn, not at its next timer. */
private fun ConnParts.resendNow() {
    slots.ack.mustWrite()
    timer.nudge()
}

/** Inside: whether a client's open move already goes where [wanted] says, so the want asks nothing more. */
internal fun ConnParts.served(wanted: MoveWanted): Served =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.serves(wanted)
        is Paths.Server -> Served.Not
    }

/** Inside: whether a client's open move already goes to [wanted]'s address on its network; the carrying socket serves nothing here. */
internal fun ConnParts.reopens(wanted: MoveWanted): Served =
    when (val paths = slots.paths) {
        is Paths.Client -> paths.paths.reopens(wanted)
        is Paths.Server -> Served.Not
    }

/** Inside: the route is where a client's socket [ticket] is, as [home] says: a move toward anywhere else is given up, and the flight says so. */
internal fun ConnParts.stays(
    now: Nanos,
    ticket: SocketTicket,
    home: MoveWanted,
) = when (val paths = slots.paths) {
    is Paths.Client ->
        when (paths.paths.stays(now, ticket, home)) {
            CameBack.GaveUp -> flight.path(now, PathMark.Skipped)
            CameBack.Nothing -> Unit
        }
    is Paths.Server -> Unit
}

/**
 * Inside: a client's socket is wanted on [wanted]'s address. Before its handshake is confirmed the want is held, and
 * asked once it is (RFC 9000 §9); after, it moves once the path from there can be probed.
 */
internal fun ConnParts.want(
    now: Nanos,
    wanted: MoveWanted,
): Want {
    val client =
        when (val paths = slots.paths) {
            is Paths.Client -> paths.paths
            is Paths.Server -> return Want.Moving
        }
    val want = client.want(now, wanted, gate())
    when (want) {
        Want.Moving -> Unit
        Want.Waiting -> flight.path(now, PathMark.Held)
        Want.Unconfirmed -> flight.path(now, PathMark.Unconfirmed)
        Want.NoUsablePath -> flight.path(now, PathMark.Refused)
        Want.Skipped -> flight.path(now, PathMark.Skipped)
    }
    return want
}
