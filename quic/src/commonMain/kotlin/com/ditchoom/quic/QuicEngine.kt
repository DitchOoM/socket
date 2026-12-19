package com.ditchoom.quic

import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration
import com.ditchoom.address.Dial

/**
 * A QUIC implementation. The contract in this module is what an application programs against; the engine is the one
 * thing it swaps, and it passes the engine it wants at the call site: `connectQuic(Quiche, Dial(host, port), alpn)`.
 * Nothing is found on the class path, so a build that names no engine ships none.
 *
 * What an engine runs is [connect], [serve] and their shared-channel forms, which the public entry points call after
 * they have set the application protocols and the observer up. An application never calls them.
 */
interface QuicEngine {
    /** Whether this engine, on this platform, can mint a [com.ditchoom.quic.trust.PeerCertificate]. */
    val peerCertificates: PeerCertificateSupport

    /** Connects to [peer], racing its candidates, or answers why not. */
    @InternalQuicApi
    suspend fun connect(
        peer: QuicPeer,
        options: QuicOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection>

    /** Binds a server on [host]:[port] with the certificate of [tls], or answers why not. */
    @InternalQuicApi
    suspend fun serve(
        port: Int,
        host: String,
        tls: QuicTlsConfig,
        options: QuicOptions,
    ): QuicServe<QuicListener>
}
