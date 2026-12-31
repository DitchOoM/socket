package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TlsIdentity

/**
 * How a QUIC server speaks TLS: [of] the [identity] it proves, then the `with` functions, each answering a new value. The identity is
 * the one a TCP server takes, held in memory; `FileSystem.readWhole` of `com.ditchoom:file` reads one from files. A setting added later is a
 * new `with` function; no compiled caller changes.
 *
 * ```kotlin given="chain: ReadBuffer, key: ReadBuffer"
 * val tls = QuicTlsConfig.of(TlsIdentity.pem(chain, key))
 * bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), tls) {
 *     serve { }
 * }
 * ```
 *
 * The bind reads the identity once and keeps none of it: the caller may clear its buffers once the bind answered. The key is never
 * written to a file; the TLS library wipes its own copy when the server ends.
 */
@Value
class QuicTlsConfig private constructor(
    /** The certificate chain and private key this server presents. */
    val identity: TlsIdentity,
    /** Which key encrypts the session tickets this server issues — and so which servers can resume them. */
    val sessionTicketKeys: QuicSessionTicketKeys,
    /**
     * Whether this server asks its clients for a certificate, in TCP's words: [ClientAuth.None] by default. [ClientAuth.Optional] with
     * [com.ditchoom.transport.tls.ClientTrust.Anchors] asks every client and refuses a certificate that does not lead to one of them, but
     * **serves a client that sends none**. [ClientAuth.Required] with named anchors rejects missing or untrusted certificates
     * during TLS before any application handler runs. It disables tickets and refuses [ServerEarlyData.Accepted] and shared
     * ticket keys. Neither mode accepts system roots for client certificates. Check [QuicHandshakeFacts.peerLeaf] for the
     * authenticated leaf when deciding what the client may do.
     */
    val clientAuth: ClientAuth,
) {
    /** This config issuing session tickets under [keys]. */
    fun withSessionTicketKeys(keys: QuicSessionTicketKeys): QuicTlsConfig = QuicTlsConfig(identity, keys, clientAuth)

    /** This config asking its clients for a certificate as [auth] says. */
    fun withClientAuth(auth: ClientAuth): QuicTlsConfig = QuicTlsConfig(identity, sessionTicketKeys, auth)

    companion object {
        /** A server presenting [identity]; tickets under [QuicSessionTicketKeys.PerServer], and no client asked for a certificate. */
        fun of(identity: TlsIdentity): QuicTlsConfig = QuicTlsConfig(identity, QuicSessionTicketKeys.PerServer, ClientAuth.None)
    }
}

/** Session ticket key material that is not [QuicSessionTicketKeys.Shared.KEY_BYTES] long; [length] is what was supplied. */
@InternalQuicApi
class InvalidSessionTicketKeyException(
    val length: ByteCount,
) : IllegalArgumentException("session ticket key material is ${QuicSessionTicketKeys.Shared.KEY_BYTES} bytes, not $length")
