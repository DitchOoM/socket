package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration

/**
 * A QUIC implementation. The contract in this module is what an application programs against; the engine is the one
 * thing it swaps, and it passes the engine it wants at the call site: `connectQuic(Quiche, Dial(host, port), alpn)`.
 * Nothing is found on the class path, so a build that names no engine ships none.
 *
 * What an engine runs is [connect], [serve] and their shared-channel forms, which the public entry points call after
 * they have set the application protocols and the observer up. An application never calls them.
 */
@SubclassOptInRequired(InternalSocketApi::class)
interface QuicEngine {
    /** Whether this engine, on this platform, can mint a [com.ditchoom.quic.trust.PeerCertificate]. */
    val peerCertificates: PeerCertificateSupport

    /**
     * Whether this engine can move a connection to another network and follow a client that moved. An engine that cannot says
     * [MigrationSupport.Unavailable], and its connections read [QuicMigration.EngineCannot] in [QuicHandshakeFacts.migration]: a fact, never a
     * failure of the connect.
     */
    val migration: MigrationSupport

    /** Connects to [to], racing its endpoints, or answers why not. */
    @InternalQuicApi
    suspend fun connect(
        to: Dial,
        options: QuicClientOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection>

    /**
     * Binds a server at [at] with the certificate of [tls], or answers why not. [transport] is the owner's: the listener and
     * its connections take their memory from its buffer factory.
     */
    @InternalQuicApi
    suspend fun serve(
        at: BindTo,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<QuicConnection>>

    /** [serve], accepting 0-RTT ([EarlyData.Accepted]): every connection of the listener is an [EarlyQuicConnection]. */
    @InternalQuicApi
    suspend fun serveEarly(
        at: BindTo,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<EarlyQuicConnection>>
}
