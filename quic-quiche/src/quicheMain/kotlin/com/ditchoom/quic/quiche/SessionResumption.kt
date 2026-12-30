package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.secure
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.quic.session.QuicSessionTicketKeys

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
     * A server's resumption outcome. `is_resumed` is the one fact both ends always have. For a full handshake a server reads TLS's reason
     * chain, which stops at "0-RTT disabled" before it reaches whether a ticket was offered.
     */
    fun serverOutcome(
        resumed: Boolean,
        reason: Int,
    ): QuicResumptionOutcome =
        if (resumed) {
            QuicResumptionOutcome.Resumed(earlyData(reason))
        } else {
            QuicResumptionOutcome.FullHandshake(
                when (reason) {
                    NO_SESSION_OFFERED -> QuicFullHandshakeReason.NoTicketOffered
                    SESSION_NOT_RESUMED -> QuicFullHandshakeReason.TicketNotResumed
                    else -> QuicFullHandshakeReason.NotReported
                },
            )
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
            val native =
                bufferFactory
                    .secure(
                        maxAllocationBytes = QuicSessionTicketKeys.Shared.KEY_BYTES.bytes,
                    ).allocate(material.remaining().bytes)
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
