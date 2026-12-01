package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.path.MoveAnswer
import com.ditchoom.socket.quic.core.path.MoveWanted
import com.ditchoom.socket.quic.core.path.Promoted
import com.ditchoom.socket.quic.core.path.Push
import com.ditchoom.socket.quic.core.path.SecondLoss
import com.ditchoom.socket.quic.core.path.Served
import com.ditchoom.socket.quic.core.path.Want
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.SocketTicket

// What the loop and the edge tell a client's paths about its sockets: each answers inside, one fact at a time.

/**
 * Inside: a client's second socket leaves from [to]'s address. The connection probes the path from it and migrates once
 * it is validated, the carrying socket carrying until then; before its handshake is confirmed (RFC 9000 §9), or when
 * the peer forbade migration, it cannot follow. A socket of an ask the connection no longer awaits changes nothing.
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
    val answer = client.move(now, to.local, to.prior, to.ticket, gate())
    val mark =
        when (answer) {
            MoveAnswer.Following -> PathMark.Moved
            MoveAnswer.Refused, MoveAnswer.NoUsablePath -> PathMark.Refused
            MoveAnswer.Stale -> return answer
        }
    network.moved()
    slots.ack.mustWrite()
    flight.path(now, mark)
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

/** Inside: the loop promoted the socket [ticket] names; a landing on it settles, and the old path's flight is resent at once. */
internal fun ConnParts.promoted(
    now: Nanos,
    ticket: SocketTicket,
) = when (val paths = slots.paths) {
    is Paths.Client ->
        when (paths.paths.promoted(ticket)) {
            Promoted.Settled -> {
                resendNow()
                pushMark(now, paths.paths.pushed())
            }
            Promoted.Stale -> Unit
        }
    is Paths.Server -> Unit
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

/**
 * Inside: a client's socket is wanted on [wanted]'s address. Before its handshake is confirmed it moves at once, and
 * the connection, which cannot follow it (RFC 9000 §9), refuses the move and stays; after, it moves once the path from
 * there can be probed.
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
    val want =
        when (handshake.confirmation()) {
            Confirmation.Pending -> client.hold.moveNow(now, wanted)
            Confirmation.Confirmed -> client.hold.want(now, wanted)
        }
    when (want) {
        Want.Moving -> Unit
        Want.Waiting -> flight.path(now, PathMark.Held)
        Want.NoUsablePath -> flight.path(now, PathMark.Refused)
        Want.Skipped -> flight.path(now, PathMark.Skipped)
    }
    return want
}
