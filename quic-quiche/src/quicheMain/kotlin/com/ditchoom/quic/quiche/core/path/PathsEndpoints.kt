package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/**
 * One local end of a client's paths: its address as quiche reads it ([key]), the loop's socket that holds it ([socket]), and the round
 * trip quiche assumes for the path from here until it has a sample ([prior]). What quiche's calls need of it is kept by whoever makes
 * them ([PathEnds]).
 */
internal class PathEnd(
    val key: PeerKey,
    val socket: SocketTicket,
    val prior: RttPrior,
)

/** Why a moved socket's endpoint has no path being validated. */
internal enum class Unprobed { NoSpareId, ValidationFailed, MigrationRefused }

/**
 * Where a client's path stands. The step that drops an endpoint retires the destination id its path holds, named by
 * the path: which id that is, is quiche's to say, as a peer's Retire Prior To moves a path onto another (RFC 9000
 * §5.1.2). Each endpoint is one of the loop's sockets: [Settled] and [Asked] have one, and a move owns the second,
 * opened beside the carrying one, until the loop promoted it ([Landing]) or it is closed.
 */
@SingleOwner(owner = "path/PathsState.kt")
internal sealed interface Move {
    /** The connection's one path leaves from [on]. */
    class Settled(
        val on: PathEnd,
    ) : Move

    /**
     * A move whose second socket is asked of the loop, or whose path is not yet migrated to: it can be given up. Each
     * open move keeps the want it was asked for, its `toward`.
     */
    sealed interface Unfinished : Move

    /**
     * A second socket was asked of the loop as [ticket], and the loop has not answered: the one path still leaves from
     * [from], and only an answer naming [ticket] moves on from here, or [abandonAt] passing, which gives the ask up.
     */
    class Asked(
        val from: PathEnd,
        val ticket: SocketTicket,
        val toward: MoveWanted,
        val abandonAt: Nanos,
    ) : Unfinished

    /**
     * A second socket leaves from [to], whose path is being validated; quiche's active path, and the carrying socket,
     * are still [from]'s.
     */
    class Probing(
        val from: PathEnd,
        val to: PathEnd,
        /** The probes of this move that found no path. */
        val failed: Int,
        val cadence: Cadence,
        val toward: MoveWanted,
    ) : Unfinished

    /**
     * A second socket leaves from [at], whose path is not being validated; quiche's active path, and the carrying
     * socket, are still [from]'s.
     */
    class Stranded(
        val from: PathEnd,
        val at: PathEnd,
        val why: Unprobed,
        val retry: Retry,
        val toward: MoveWanted,
    ) : Unfinished

    /**
     * quiche migrated to [to]'s validated path and the loop is asked to promote its socket. [from]'s socket, id and
     * flight are kept until the loop says it promoted [to]'s socket, or lost it, and the connection migrates back. The
     * move was asked [toward] its want.
     */
    class Landing(
        val from: PathEnd,
        val to: PathEnd,
        val toward: MoveWanted,
        val promotion: Promotion = Promotion.Asked.Leaving,
    ) : Move
}

/**
 * Where a landing stands with the loop's promotion of its socket. A move made at once (the old path was dark) lands before
 * its path is validated, and the loop is asked to promote the socket only once it is; until then the old socket and its
 * endpoint stay, so a validation that fails goes back to them.
 */
internal sealed interface Promotion {
    /** The loop was asked to promote the socket. */
    sealed interface Asked : Promotion {
        /** The path it leaves is given up once it did. */
        data object Leaving : Asked

        /** The path it leaves stays open beside the new one ([Several]). */
        data object Keeping : Asked
    }

    /** The path is being validated; [failed] earlier validations of this move found no path. */
    class Validating(
        val failed: Int,
        val cadence: Cadence,
    ) : Promotion
}

/** Whether an answer of the loop names the socket a move asked for and still awaits. */
internal sealed interface Awaited {
    class Ask(
        val asked: Move.Asked,
    ) : Awaited

    /** No move awaits the socket the answer names: it was given up or replaced, and the answer changes nothing. */
    data object Stale : Awaited
}

/** Whether this move awaits the loop's answer for socket [ticket]. */
internal fun Move.awaiting(ticket: SocketTicket): Awaited =
    when (this) {
        is Move.Asked -> if (this.ticket == ticket) Awaited.Ask(this) else Awaited.Stale
        is Move.Settled, is Move.Probing, is Move.Stranded, is Move.Landing -> Awaited.Stale
    }

/** What the loop losing or promoting a second socket meets: the move that holds it, or none. */
internal sealed interface Holding {
    /** The second socket of a move not yet migrated to: the move ends. */
    class Unfinished(
        val move: Move.Unfinished,
    ) : Holding

    /** The socket quiche migrated to, not yet promoted. */
    class Landing(
        val landing: Move.Landing,
    ) : Holding

    /** No move holds the socket the loop named: it was given up, replaced or promoted already, and nothing changes. */
    data object Stale : Holding
}

/** Which move holds socket [ticket] open as its second one. */
internal fun Move.holding(ticket: SocketTicket): Holding =
    when (this) {
        is Move.Settled, is Move.Asked -> Holding.Stale
        is Move.Probing -> if (to.socket == ticket) Holding.Unfinished(this) else Holding.Stale
        is Move.Stranded -> if (at.socket == ticket) Holding.Unfinished(this) else Holding.Stale
        is Move.Landing -> if (to.socket == ticket) Holding.Landing(this) else Holding.Stale
    }

/** Whether a path answered within a span. */
internal enum class Answered { Not, Yes }
