package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicSessionTicketKeys

/**
 * TLS configuration for a QUIC server: [of] the certificate chain and the private key, then the `with` functions, each answering a
 * new value. A setting added later is a new `with` function; no compiled caller changes.
 *
 * ```
 * QuicTlsConfig.of("chain.pem", "key.pem").withSessionTicketKeys(QuicSessionTicketKeys.PerServer)
 * ```
 */
@Value
class QuicTlsConfig private constructor(
    /** Path to PEM-encoded certificate chain file. */
    val certChainPath: String,
    /** Path to PEM-encoded private key file. */
    val privKeyPath: String,
    /** Which key encrypts the session tickets this server issues — and so which servers can resume them. */
    val sessionTicketKeys: QuicSessionTicketKeys,
) {
    /** This config issuing session tickets under [keys]. */
    fun withSessionTicketKeys(keys: QuicSessionTicketKeys): QuicTlsConfig =
        QuicTlsConfig.of(certChainPath, privKeyPath).withSessionTicketKeys(keys)

    companion object {
        /** A server presenting the PEM chain at [certChainPath] and the PEM key at [privKeyPath]; tickets under [QuicSessionTicketKeys.PerServer]. */
        fun of(
            certChainPath: String,
            privKeyPath: String,
        ): QuicTlsConfig = QuicTlsConfig.of(certChainPath, privKeyPath).withSessionTicketKeys(QuicSessionTicketKeys.PerServer)
    }
}

/** Session ticket key material that is not [QuicSessionTicketKeys.Shared.KEY_BYTES] long; [length] is what was supplied. */
class InvalidSessionTicketKeyException(
    val length: ByteCount,
) : IllegalArgumentException("session ticket key material is ${QuicSessionTicketKeys.Shared.KEY_BYTES} bytes, not $length")
