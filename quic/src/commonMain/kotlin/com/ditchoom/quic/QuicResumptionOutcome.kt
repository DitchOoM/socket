package com.ditchoom.quic

import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicSessionTicketKeys

/**
 * How a connection's handshake used a session ticket — read from [QuicHandshakeFacts.resumption] on either end.
 * Whether the session was resumed is the one fact both ends always know; the rest is what TLS reports
 * from this endpoint's side.
 */
sealed interface QuicResumptionOutcome {
    /** The server resumed the session (RFC 8446 §2.2): no certificate was exchanged. [earlyData] is 0-RTT's fate. */
    @Value
    class Resumed(
        val earlyData: QuicEarlyDataOutcome,
    ) : QuicResumptionOutcome

    /** The handshake was full, for [reason]. Any 0-RTT data was discarded by the server and replayed in 1-RTT. */
    @Value
    class FullHandshake(
        val reason: QuicFullHandshakeReason,
    ) : QuicResumptionOutcome
}

/** Why a handshake did not resume a session, as far as this endpoint can tell. */
sealed interface QuicFullHandshakeReason {
    /** No session ticket was offered. */
    data object NoTicketOffered : QuicFullHandshakeReason

    /**
     * The client passed a ticket and did not offer it: the certificate was checked as for a client without one, nothing went as 0-RTT, and a
     * [com.ditchoom.quic.session.QuicResumption.ResumeWithEarlyData] block ran after the server passed its check, as ordinary data. Discard
     * the ticket. Reported by the client only.
     */
    sealed interface TicketNotOffered : QuicFullHandshakeReason {
        /**
         * The ticket was won for another server name or under another [com.ditchoom.quic.trust.QuicCertificateCheck] than this connection's.
         * Also a ticket restored from its serialized form that was won under a check with
         * [ServerCertVerifier][com.ditchoom.quic.trust.ServerCertVerifier]s: code cannot be written, so nobody can say that they are the same.
         */
        data object WonUnderAnotherCheck : TicketNotOffered

        /** The serialized form does not say which check the ticket was won under: it was written before 5.0.0-alpha19, or it is no ticket. */
        data object Unreadable : TicketNotOffered
    }

    /**
     * The client passed a ticket the engine could not load — [engineError] is its error code — so no
     * session was offered. Discard the stored ticket. Reported by the client only.
     */
    @Value
    class TicketUnusable(
        val engineError: Int,
    ) : QuicFullHandshakeReason

    /**
     * A ticket was offered and the server could not resume it: expired, encrypted under a key the server
     * does not hold (see [QuicSessionTicketKeys]), or issued by a different server.
     */
    data object TicketNotResumed : QuicFullHandshakeReason

    /**
     * Not reported: on a server with 0-RTT disabled, TLS reports only that, not whether the client
     * offered a ticket. Enable [QuicServerOptions.earlyData] on the server to tell the two apart.
     */
    data object NotReported : QuicFullHandshakeReason
}
