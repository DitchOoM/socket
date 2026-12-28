package com.ditchoom.quic.quiche.core.udp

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

/** Why the loop closed the socket a landed move left. The endpoint leaving ends the connection, and is recorded as that. */
internal enum class LeftEnd {
    /** Reading it failed for good: the socket is closed. */
    SocketFailed,

    /** A further move needed the slot, so at most two sockets are open: it was read empty first. */
    FurtherMove,

    /** The connection closed the left socket's ticket: read empty first. */
    MoveGivenUp,
}
