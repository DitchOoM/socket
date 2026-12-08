package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.session.QuicSessionTicketKeys

/** TLS configuration for a QUIC server. */
data class QuicTlsConfig(
    /** Path to PEM-encoded certificate chain file. */
    val certChainPath: String,
    /** Path to PEM-encoded private key file. */
    val privKeyPath: String,
    @Deprecated(
        "Read by no server: every QUIC server, Apple included, loads the PEM certChainPath and " +
            "privKeyPath. Removed in 5.0.",
        level = DeprecationLevel.WARNING,
    )
    val pkcs12Path: String? = null,
    @Deprecated(
        "Read by no server: every QUIC server, Apple included, loads the PEM certChainPath and " +
            "privKeyPath. Removed in 5.0.",
        level = DeprecationLevel.WARNING,
    )
    val pkcs12Password: String? = null,
    /** Which key encrypts the session tickets this server issues — and so which servers can resume them. */
    val sessionTicketKeys: QuicSessionTicketKeys = QuicSessionTicketKeys.PerServer,
)

/** Session ticket key material that is not [QuicSessionTicketKeys.Shared.KEY_BYTES] long; [length] is what was supplied. */
class InvalidSessionTicketKeyException(
    val length: Int,
) : IllegalArgumentException("session ticket key material is ${QuicSessionTicketKeys.Shared.KEY_BYTES} bytes, not $length")
