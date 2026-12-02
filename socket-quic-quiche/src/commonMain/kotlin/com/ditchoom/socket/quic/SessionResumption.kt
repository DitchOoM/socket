package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.crypto.secure

/**
 * BoringSSL's `ssl_early_data_reason_t` values, as `quiche_conn_early_data_reason` reports them, and
 * their decoding into the public outcome types. The numbering is BoringSSL's (`include/openssl/ssl.h`).
 */
internal object QuicEarlyDataReason {
    /** Not settled yet: a client that offered 0-RTT before the server's EncryptedExtensions. */
    const val UNKNOWN = 0
    const val DISABLED = 1
    const val ACCEPTED = 2
    const val PEER_DECLINED = 4
    const val NO_SESSION_OFFERED = 5
    const val SESSION_NOT_RESUMED = 6
    const val UNSUPPORTED_FOR_SESSION = 7
    const val HELLO_RETRY_REQUEST = 8
    const val ALPN_MISMATCH = 9
    const val TICKET_AGE_SKEW = 12
    const val QUIC_PARAMETER_MISMATCH = 13

    /** 0-RTT's fate on a resumed connection. */
    fun earlyData(reason: Int): QuicEarlyDataOutcome =
        when (reason) {
            ACCEPTED -> QuicEarlyDataOutcome.Accepted
            DISABLED -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.NotEnabled)
            PEER_DECLINED -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.DeclinedByPeer)
            UNSUPPORTED_FOR_SESSION -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.NotPermittedBySession)
            HELLO_RETRY_REQUEST -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.HelloRetryRequest)
            ALPN_MISMATCH -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.AlpnMismatch)
            TICKET_AGE_SKEW -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.TicketAgeSkew)
            QUIC_PARAMETER_MISMATCH -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.TransportParametersChanged)
            else -> QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.Unrecognized(reason))
        }

    /**
     * The handshake's resumption outcome for [role]. `is_resumed` is the one fact both ends always have.
     * For a full handshake a client knows what it [offer]ed; a server reads TLS's reason chain, which
     * stops at "0-RTT disabled" before it reaches whether a ticket was offered.
     */
    fun outcome(
        role: QuicRole,
        offer: SessionOffer,
        resumed: Boolean,
        reason: Int,
    ): QuicResumptionOutcome =
        if (resumed) {
            QuicResumptionOutcome.Resumed(earlyData(reason))
        } else {
            QuicResumptionOutcome.FullHandshake(
                when (role) {
                    QuicRole.Client ->
                        when (offer) {
                            SessionOffer.None -> QuicFullHandshakeReason.NoTicketOffered
                            is SessionOffer.Unusable -> QuicFullHandshakeReason.TicketUnusable(offer.quicheError)
                            is SessionOffer.Offered -> QuicFullHandshakeReason.TicketNotResumed
                        }
                    QuicRole.Server ->
                        when (reason) {
                            NO_SESSION_OFFERED -> QuicFullHandshakeReason.NoTicketOffered
                            SESSION_NOT_RESUMED -> QuicFullHandshakeReason.TicketNotResumed
                            else -> QuicFullHandshakeReason.NotReported
                        }
                },
            )
        }
}

/**
 * The session a client offered before its first flight. A server driver takes [None]: its handshake
 * answers the peer's offer, which TLS reports to it directly.
 */
sealed interface SessionOffer {
    /** When the first flight may leave. Only a session quiche took can carry 0-RTT, so only it can be held. */
    val firstFlight: FirstFlight

    /** No session: a client without a ticket, and every server. */
    data object None : SessionOffer {
        override val firstFlight = FirstFlight.Immediate
    }

    /** quiche refused the ticket (`quiche_conn_set_session` returned [quicheError]), so none was offered. */
    data class Unusable(
        val quicheError: Int,
    ) : SessionOffer {
        override val firstFlight = FirstFlight.Immediate
    }

    /** quiche took the ticket. */
    data class Offered(
        override val firstFlight: FirstFlight,
    ) : SessionOffer
}

/** When a client driver may send its first flight. */
sealed interface FirstFlight {
    /** As soon as the driver starts. */
    data object Immediate : FirstFlight
}

/**
 * Offer [resumption]'s ticket on [conn] — a client connection quiche has created and not yet sent or
 * received on — and say what was offered. Runs on the connect path before the driver starts, the only
 * moment `quiche_conn_set_session` is valid and nothing else can touch [conn].
 */
internal fun QuicheApi.offerSession(
    conn: QuicheConn,
    resumption: QuicResumption,
    bufferFactory: BufferFactory,
): SessionOffer {
    val (ticket, firstFlight) =
        when (resumption) {
            QuicResumption.None -> return SessionOffer.None
            is QuicResumption.Resume -> resumption.ticket to FirstFlight.Immediate
            // Refused by [clientAlpnOffer] before the connection is made.
            is QuicResumption.ResumeWithEarlyData -> resumption.ticket to FirstFlight.Immediate
        }
    val serialized = ticket.serialized()
    val native = bufferFactory.allocate(serialized.remaining())
    return try {
        native.write(serialized)
        native.resetForRead()
        val rc = connSetSession(conn, native.driverOwnedNativeAddress(), native.remaining())
        if (rc < 0) SessionOffer.Unusable(rc) else SessionOffer.Offered(firstFlight)
    } finally {
        native.freeNativeMemory()
    }
}

/**
 * The application protocols a **client** connection of this engine offers. It sends no 0-RTT: a
 * [QuicResumption.ResumeWithEarlyData] connect fails here, before the connection opens a socket; `connectQuic` sends it.
 */
internal fun clientAlpnOffer(options: QuicOptions): List<String> =
    when (options.resumption) {
        QuicResumption.None, is QuicResumption.Resume -> options.alpnProtocols
        is QuicResumption.ResumeWithEarlyData ->
            throw UnsupportedOperationException("0-RTT is sent by connectQuic; withQuicConnection sends none")
    }

/**
 * Read [conn]'s serialized session as a ticket for [protocol], the connection's negotiated application
 * protocol. [QuicSessionTicketState.NotIssued] when no ticket has arrived, and when [protocol] is empty
 * — a backend that cannot report the ALPN cannot say what an offer of this session would speak, and a
 * ticket that cannot name its protocol is one no connection may offer with 0-RTT.
 */
internal fun QuicheApi.readSessionTicket(
    conn: QuicheConn,
    bufferFactory: BufferFactory,
    protocol: String,
): QuicSessionTicketState {
    if (protocol.isEmpty()) return QuicSessionTicketState.NotIssued
    val length = connSession(conn, 0L, 0)
    if (length <= 0) return QuicSessionTicketState.NotIssued
    val native = bufferFactory.allocate(length)
    try {
        val copied = connSession(conn, native.driverOwnedNativeAddress(), length)
        if (copied != length) return QuicSessionTicketState.NotIssued
        native.setLimit(length)
        return QuicSessionTicketState.Issued(QuicSessionTicket.restore(native, protocol))
    } finally {
        native.freeNativeMemory()
    }
}

/**
 * Install [keys] on a server's quiche [config]. [QuicSessionTicketKeys.PerServer] leaves BoringSSL's
 * own per-config key in place; one config serves every connection the server accepts, so its tickets
 * resume on any of them.
 */
internal fun QuicheApi.applySessionTicketKeys(
    config: QuicheConfig,
    keys: QuicSessionTicketKeys,
    bufferFactory: BufferFactory,
) {
    when (keys) {
        QuicSessionTicketKeys.PerServer -> Unit
        is QuicSessionTicketKeys.Shared -> {
            val material = keys.material()
            // A secure buffer wipes its whole backing on free, so the key does not linger in a pooled buffer.
            val native = bufferFactory.secure(maxAllocationBytes = QuicSessionTicketKeys.Shared.KEY_BYTES).allocate(material.remaining())
            try {
                native.write(material)
                native.resetForRead()
                val rc = configSetTicketKey(config, native.driverOwnedNativeAddress(), native.remaining())
                if (rc < 0) throw SessionTicketKeyRefused(rc)
            } finally {
                native.freeNativeMemory()
            }
        }
    }
}

/** quiche refused session ticket key material of the one length it accepts; [quicheError] is its code. */
internal class SessionTicketKeyRefused(
    val quicheError: Int,
) : IllegalStateException("quiche refused the session ticket key (error $quicheError)")
