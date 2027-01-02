package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Inside: [event] happened to the connection's paths. */
internal class PathWork(
    private val event: PathEvent,
) : ConnWork() {
    override fun run(inside: Inside) = inside.path(event)

    override fun gone(end: ConnEnd) = Unit
}

/** Where a client's second socket, [ticket], leaves from, and the round trip assumed of the network it is on. */
internal class MoveTo(
    val local: PeerKey,
    val prior: RttPrior,
    val ticket: SocketTicket,
)

// What a client's loop says of its sockets, each one event of the connection's paths.

/** The carrying socket failed for good, as [fault] says, and the connection is to live on. */
internal fun socketGoneWork(fault: SocketFault) = PathWork(PathEvent.SocketGone(fault))

/** The loop opened a second socket, which leaves from [to]. */
internal fun openedWork(to: MoveTo) = PathWork(PathEvent.Opened(to.ticket, to.local, to.prior))

/** The loop opened no socket [ticket], as [why] says; the connection stays. */
internal fun notOpenedWork(
    ticket: SocketTicket,
    why: MoveRefusal,
) = PathWork(PathEvent.NotOpened(ticket, why))

/** The socket [ticket] names carries from now on. */
internal fun promotedWork(ticket: SocketTicket) = PathWork(PathEvent.Promoted(ticket))

/** The loop lost the socket [ticket] names, open for a move. */
internal fun besideLostWork(ticket: SocketTicket) = PathWork(PathEvent.BesideLost(ticket))

/** The loop closed the socket a landed move left, as [why] says. */
internal fun leftClosedWork(why: LeftEnd) = PathWork(PathEvent.LeftClosed(why))

/** The carrying socket, which had taken nothing, takes datagrams again. */
internal fun roomAgainWork() = PathWork(PathEvent.RoomAgain)

/** The carrying socket is on the network the platform names. */
internal fun usableWork() = PathWork(PathEvent.Reported(NetworkChange.Usable))

/** Inside: the client let its standby link go, and [carried] says it was taken. */
internal class UnpinnedWork(
    private val carried: CarriedCell,
) : ConnWork() {
    override fun run(inside: Inside) {
        inside.path(PathEvent.StandbyLetGo)
        carried.unpinned()
    }

    override fun gone(end: ConnEnd) = Unit
}

/** What asking a client connection to move answered: asked of its loop, or refused at once, as [Refused.why] says. */
internal sealed interface MoveAsk {
    data object Asked : MoveAsk

    class Refused(
        val why: MoveRefusal,
    ) : MoveAsk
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
