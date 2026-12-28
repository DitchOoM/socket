package com.ditchoom.quic.quiche.core.path

import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** What a client whose socket is wanted on another address answers. */
internal enum class Want {
    /** The socket is being moved. */
    Moving,

    /** The socket waits where it is for a spare id from the peer. */
    Waiting,

    /**
     * The handshake is not confirmed, so the socket cannot move yet (RFC 9000 §9): the want is held, in place of any
     * held before it, and asked once the handshake is confirmed.
     */
    Unconfirmed,

    /** The peer gave no spare id and is silent, so none can come: the connection cannot follow its socket. */
    NoUsablePath,

    /**
     * Nothing moves and nothing waits: an optional want with no spare id in hand, behind a landing or before the handshake
     * is confirmed; or a want for the address the socket is on, which drops one held until the handshake is confirmed.
     */
    Skipped,
}

/**
 * What a client's connection asks of its loop's sockets: loop work, and a no-op there for a ticket the loop no longer
 * holds.
 */
internal sealed interface SocketAsk {
    /**
     * A socket where [wanted] says, beside the carrying one, named [ticket]; the loop answers naming [ticket], with the socket or a
     * refusal.
     */
    class OpenBeside(
        val ticket: SocketTicket,
        val wanted: MoveWanted,
    ) : SocketAsk

    /**
     * The socket [ticket] names carries from now on, and the old one is read, never written, until an event ends
     * it: what the peer had in flight to it still arrives, however long the peer takes to follow the move. A stock quiche
     * peer never resends what it sent toward an address that disappeared, so no clock may close it.
     */
    class Promote(
        val ticket: SocketTicket,
    ) : SocketAsk

    /** The socket [ticket] names, which does not carry, is closed. */
    class CloseBeside(
        val ticket: SocketTicket,
    ) : SocketAsk
}

/** Whether a move's socket was asked of the loop, or waits for a landing to be promoted or lost first. */
internal enum class Opening { Asked, AfterLanding }
