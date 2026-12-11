package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.quic.session.QuicSessionTicketKeys

/** TLS configuration for a QUIC server. */
data class QuicTlsConfig(
    /** Path to PEM-encoded certificate chain file. */
    val certChainPath: String,
    /** Path to PEM-encoded private key file. */
    val privKeyPath: String,
    /** Which key encrypts the session tickets this server issues — and so which servers can resume them. */
    val sessionTicketKeys: QuicSessionTicketKeys = QuicSessionTicketKeys.PerServer,
)

/** Session ticket key material that is not [QuicSessionTicketKeys.Shared.KEY_BYTES] long; [length] is what was supplied. */
class InvalidSessionTicketKeyException(
    val length: ByteCount,
) : IllegalArgumentException("session ticket key material is ${QuicSessionTicketKeys.Shared.KEY_BYTES} bytes, not $length")
