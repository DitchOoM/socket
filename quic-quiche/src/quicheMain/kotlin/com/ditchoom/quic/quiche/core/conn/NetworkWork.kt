package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Inside: the network changed as [change] says. */
internal class NetworkWork(
    private val change: NetworkChange,
) : ConnWork() {
    override fun run(inside: Inside) = inside.network(change)

    override fun gone(end: ConnEnd) = Unit
}

/** Where a client's second socket, [ticket], leaves from, and the round trip assumed of the network it is on. */
internal class MoveTo(
    val local: PeerKey,
    val prior: RttPrior,
    val ticket: SocketTicket,
)

/** Inside: the client's socket is wanted on another address ([Inside.moveWanted]). */
internal class MoveWantedWork(
    private val wanted: MoveWanted,
) : ConnWork() {
    override fun run(inside: Inside) = inside.moveWanted(wanted)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the client's socket carries an address now on another network, and is wanted on a port of its own there ([Inside.reopen]). */
internal class ReopenWork(
    private val wanted: MoveWanted,
) : ConnWork() {
    override fun run(inside: Inside) = inside.reopen(wanted)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the route to the peer is where the socket [ticket] names is, as [home] says ([Inside.stays]). */
internal class StaysWork(
    private val ticket: SocketTicket,
    private val home: MoveWanted,
) : ConnWork() {
    override fun run(inside: Inside) = inside.stays(ticket, home)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the client's path went silent, and its socket is wanted on a fresh port of [wanted]'s address ([Inside.rebind]). */
internal class RebindWork(
    private val wanted: MoveWanted,
) : ConnWork() {
    override fun run(inside: Inside) = inside.rebind(wanted)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the client let its standby link go ([Inside.unpinned]), and [carried] says it was taken. */
internal class UnpinnedWork(
    private val carried: CarriedCell,
) : ConnWork() {
    override fun run(inside: Inside) {
        inside.unpinned()
        carried.unpinned()
    }

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the client's loop opened a second socket, which leaves from [to]. */
internal class MovedWork(
    private val to: MoveTo,
) : ConnWork() {
    override fun run(inside: Inside) = inside.moved(to)

    override fun gone(end: ConnEnd) = Unit
}

/** Why the loop refused a move: the connection stays on the socket that carries it. */
internal sealed interface MoveRefusal {
    /** No second socket could be opened at the address the move asked for. */
    data object Unopened : MoveRefusal

    /** The carrying socket is the caller's: no other socket can replace it. */
    data object SocketLent : MoveRefusal

    /** The socket's io opens no second socket: it follows the device's paths by itself, or not at all. */
    data object NoSecond : MoveRefusal

    /** The move asked for a socket pinned to a network, and the socket's io pins none. */
    data object Unpinnable : MoveRefusal

    /** The connection is pinned to its radio's network ([com.ditchoom.quic.MigrationPolicy.Pinned]): it never leaves it. */
    data object Pinned : MoveRefusal
}

/** What asking a client connection to move answered: asked of its loop, or refused at once, as [Refused.why] says. */
internal sealed interface MoveAsk {
    data object Asked : MoveAsk

    class Refused(
        val why: MoveRefusal,
    ) : MoveAsk
}

/** Inside: the loop refused the socket [ticket] the connection asked for, as [why] says; the connection stays. */
internal class MoveRefusedWork(
    private val ticket: SocketTicket,
    private val why: MoveRefusal,
) : ConnWork() {
    override fun run(inside: Inside) = inside.moveRefused(ticket, why)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the loop lost the socket [ticket] names, open for a move, which died or could not be reopened; the move ends. */
internal class BesideLostWork(
    private val ticket: SocketTicket,
) : ConnWork() {
    override fun run(inside: Inside) = inside.secondLost(ticket)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the loop's carrying socket failed for good, as [fault] says, and the connection is to live on ([Inside.socketLost]). */
internal class SocketLostWork(
    private val fault: SocketFault,
) : ConnWork() {
    override fun run(inside: Inside) = inside.socketLost(fault)

    override fun gone(end: ConnEnd) = Unit
}

/** Why the loop closed the socket a landed move left. The endpoint leaving ends the connection, and is recorded as that. */
internal enum class LeftEnd {
    /** Reading it failed for good: the socket is closed. */
    SocketFailed,

    /** A further move needed the slot, so at most two sockets are open: it was read empty first. */
    FurtherMove,

    /** The connection closed the left socket's ticket: read empty first. */
    MoveGivenUp,
}

/** Inside: the loop closed the socket [ticket] names, which a landed move left, as [why] says. */
internal class LeftClosedWork(
    private val ticket: SocketTicket,
    private val why: LeftEnd,
) : ConnWork() {
    override fun run(inside: Inside) = inside.leftClosed(ticket, why)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the loop promoted the second socket [ticket] names, which carries the connection from now on. */
internal class PromotedWork(
    private val ticket: SocketTicket,
) : ConnWork() {
    override fun run(inside: Inside) = inside.promoted(ticket)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: the loop routed [spare] to this server connection; quiche hands them to the peer. */
internal class IssueIdsWork(
    private val spare: List<SpareId>,
) : ConnWork() {
    override fun run(inside: Inside) = inside.issue(spare)

    override fun gone(end: ConnEnd) = Unit
}

/**
 * Inside: the network refused the first datagram of the connection it was handed; a handshake judges what that means.
 */
internal class SendsRefusedWork : ConnWork() {
    override fun run(inside: Inside) = inside.sendsRefused()

    override fun gone(end: ConnEnd) = Unit
}
