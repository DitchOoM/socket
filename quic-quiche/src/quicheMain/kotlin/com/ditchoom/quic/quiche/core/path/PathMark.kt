package com.ditchoom.quic.quiche.core.path

import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.MoveRefusal

/** A change of a connection's path, as its flight recording names it. */
internal enum class PathMark {
    /** The client's loop opened a socket on a new local address and the path from it is probed. */
    Moved,

    /** The probed path was validated and the connection migrated to it. */
    Migrated,

    /** A move was refused, the connection staying on its socket: it could not follow, open, or keep the new one. */
    Refused,
    OpenRefused,

    /** A move was refused because the caller lent the socket that carries the connection. */
    LentRefused,

    /** A move was refused because the socket's io opens no second socket. */
    NoSecond,

    /** A move was refused because it asked for a socket pinned to a network, and the socket's io pins none. */
    Unpinnable,

    /** A move was refused because the connection is pinned to its radio's network, which it never leaves. */
    PinnedRefused,

    /**
     * An optional move (a way back off the standby link) was let pass: no spare id in hand, or behind a landing. Or the route came back to the
     * socket that carries, and the move it had asked for was given up.
     */
    Skipped,

    /** The standby link was let go: no move onto it is owed or kept unfinished. */
    Unpinned,
    SecondLost,

    /** Quiche gave up validating the probed path or closed it: it is probed again later, or the move is given up. */
    ProbeFailed,
    Abandoned,

    /** A stranded endpoint was probed again, or tried to be. */
    Reprobed,

    /** The path being validated was asked for a fresh PATH_CHALLENGE. */
    Challenged,

    /**
     * The client pushed one of its own ids out to the peer (RFC 9000 §5.1.2); or owed one and held it, quiche holding as
     * many of its ids as it can; or owed one and quiche refused it.
     */
    PushedOut,
    PushAtCapacity,
    PushRefused,

    /** The client's socket was wanted on another address and waits where it is for a spare id from the peer. */
    Held,

    /** The client's socket was wanted on another address before the handshake was confirmed: asked once it is. */
    Unconfirmed,

    /** The active path stopped answering ([PathNews.Silent]), or answered again. */
    Silent,
    Answering,

    /** A read waited on a quiet path with nothing in flight: the client sent one PING (the awaiting-peer probe). */
    Pinged,

    /**
     * A silent path asked for a fresh port, or one whose answer was late for another network; or it answered first, was
     * served, held or forbidden; or gave its move up.
     */
    Rebind,
    RebindStale,
    RebindServed,
    RebindHeld,
    RebindForbidden,
    RebindGaveUp,

    /**
     * The socket a landed move left was closed: reading it failed for good; a further move
     * needed the slot (it was read empty first); or the connection gave that socket's move up. A close at the
     * connection's close point is not recorded: the connection's end says why.
     */
    LeftClosedSocketFailed,
    LeftClosedFurtherMove,
    LeftClosedMoveGivenUp,

    /**
     * A report named another network under the carrying socket's address and the socket asked for on it could not be opened:
     * the carrying socket stays and the connection probes it at once. The report was a hint; only the socket's own failure
     * or the idle timeout end the connection.
     */
    ReopenKept,

    /**
     * The carrying socket failed for good (the system took it, or its network went): the connection has no path now, and asks for another
     * socket at once, on a ladder, and at each network news. [Migrated] ends that; else the idle timeout does.
     */
    SocketLost,

    /** The path opened ahead answered, and stays open beside the one that carries ([Several]). */
    KeptBeside,
}

/** How the flight names a socket that was not opened, as this says. */
internal fun MoveRefusal.mark(): PathMark =
    when (this) {
        is MoveRefusal.Unopened -> PathMark.OpenRefused
        is MoveRefusal.SocketLent -> PathMark.LentRefused
        is MoveRefusal.NoSecond -> PathMark.NoSecond
        is MoveRefusal.Unpinnable -> PathMark.Unpinnable
        is MoveRefusal.Pinned -> PathMark.PinnedRefused
    }

/** How the flight names the close of a left socket, as this says. */
internal fun LeftEnd.mark(): PathMark =
    when (this) {
        LeftEnd.SocketFailed -> PathMark.LeftClosedSocketFailed
        LeftEnd.FurtherMove -> PathMark.LeftClosedFurtherMove
        LeftEnd.MoveGivenUp -> PathMark.LeftClosedMoveGivenUp
    }
