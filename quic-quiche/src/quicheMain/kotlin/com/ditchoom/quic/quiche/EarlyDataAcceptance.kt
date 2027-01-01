package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.core.conn.Negotiation
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.tls.ApplicationProtocol

/** Whether a server connection accepted the client's 0-RTT before its handshake completed. */
internal sealed interface EarlyDataAcceptance {
    /** Not accepted: none offered, declined, not decided yet, or a client connection. */
    data object None : EarlyDataAcceptance

    /** Accepted while the handshake was in progress, which had already settled [applicationProtocol] and [resumption]. */
    data class Accepted(
        val applicationProtocol: ApplicationProtocol,
        val resumption: QuicResumptionOutcome,
    ) : EarlyDataAcceptance
}

/** What a connection's completed handshake settled, for a reader that may come after the connection closed. */
internal sealed interface HandshakeRecord {
    /** The handshake has not completed. */
    data object Pending : HandshakeRecord

    /**
     * The handshake completed with [applicationProtocol], used a session ticket as [resumption] says, the peer presented
     * [leaf], the peer agreed to carry datagrams or not as [datagrams] says, and the connection can move or not as [migration] says.
     */
    data class Settled(
        val applicationProtocol: ApplicationProtocol,
        val resumption: QuicResumptionOutcome,
        val leaf: LeafCert,
        val datagrams: Negotiation,
        /** Whether this connection can move, and why not when it cannot. */
        val migration: QuicMigration,
    ) : HandshakeRecord
}

/** How a connection's handshake ended. */
internal sealed interface HandshakeSettled {
    /**
     * The handshake completed. [resumption] is how it used a session ticket, read at that moment, so a
     * caller that learns of the completion after the connection has closed again still has it.
     */
    class Confirmed(
        val resumption: QuicResumptionOutcome,
    ) : HandshakeSettled

    /** The connection closed, or its driver was torn down, before the handshake completed. */
    data object Failed : HandshakeSettled

    /** The system refused to send the handshake because this app lacks [access]; [remedy] says how it gets it. */
    data class Denied(
        val access: NetworkAccess,
        val remedy: String,
    ) : HandshakeSettled
}

/**
 * Whether a server connection's handler starts as soon as the handshake completes or its 0-RTT is accepted, or only once the client's
 * chain was judged (by `ClientCheck`): its connection is offered to nobody, and nothing of the client is read, before then.
 */
internal sealed interface OfferHold {
    data object Open : OfferHold

    data object UntilJudged : OfferHold
}

/** When a server connection's handler starts. */
internal sealed interface HandlerStart {
    /** Neither 0-RTT accepted nor the handshake settled yet. */
    data object NotYet : HandlerStart

    /** Whether the handler runs at all, decided. */
    sealed interface Decided : HandlerStart

    /** The client's 0-RTT was accepted, or the handshake completed. */
    data object Now : Decided

    /** The connection closed before either: there is nothing to serve. */
    data object Never : Decided
}
