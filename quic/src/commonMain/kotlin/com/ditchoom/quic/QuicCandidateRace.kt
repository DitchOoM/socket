package com.ditchoom.quic

import com.ditchoom.address.SocketAddress

/**
 * Which endpoint a connection was dialled at, and what became of the candidates that lost.
 *
 * The race a connect ran over the endpoints of its [com.ditchoom.address.Dial]: for a peer-to-peer connect the
 * winning candidate *is* the result — it is the pair that was nominated, and the one a caller reports
 * back to its signalling server.
 */
sealed interface QuicCandidateRace {
    /** One candidate, so nothing to race: it was dialled and it answered. */
    data class Unopposed(
        val endpoint: SocketAddress,
    ) : QuicCandidateRace

    /** [winner] completed its handshake first; every other candidate ended as [lost] says. */
    data class Raced(
        val winner: SocketAddress,
        val lost: List<QuicCandidateLoss>,
    ) : QuicCandidateRace {
        init {
            require(lost.isNotEmpty()) { "a race has at least one losing candidate; one candidate is Unopposed" }
        }
    }
}

/**
 * Why one candidate is not the connection. Exhaustive over what can actually happen to an attempt: it
 * never ran, it failed, it was still running when another won, or it finished too late and was closed.
 * There is no fifth thing, and in particular there is no state in which an attempt that opened a socket
 * is still holding one.
 */
sealed interface QuicCandidateLoss {
    val endpoint: SocketAddress

    /** The pacer never reached it: the race was decided while it was still waiting its turn. */
    data class NeverAttempted(
        override val endpoint: SocketAddress,
    ) : QuicCandidateLoss

    /** Its handshake failed on its own, and the failure said nothing that would stop the others. */
    data class HandshakeFailed(
        override val endpoint: SocketAddress,
        val error: Throwable,
    ) : QuicCandidateLoss

    /** Still handshaking when another candidate won; cancelled, and everything it had acquired released. */
    data class Abandoned(
        override val endpoint: SocketAddress,
    ) : QuicCandidateLoss

    /**
     * Its handshake completed after the race was decided, so it is a second live connection to the same
     * peer: closed with CONNECTION_CLOSE, its socket released and its quiche connection freed.
     */
    data class ClosedAsLate(
        override val endpoint: SocketAddress,
    ) : QuicCandidateLoss
}
