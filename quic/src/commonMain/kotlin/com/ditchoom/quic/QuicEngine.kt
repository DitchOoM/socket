package com.ditchoom.quic

import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AddressedDatagramChannel
import kotlin.time.Duration

/**
 * A QUIC implementation. The contract in this module is what an application programs against; the engine is the one
 * thing it swaps, and it passes the engine it wants at the call site: `QuicConnection.connect(Quiche, host, port, alpn)`.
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

    /** [connect], then [block] with the connection, which closes when [block] ends. */
    @InternalQuicApi
    suspend fun <R> connect(
        peer: QuicPeer,
        options: QuicOptions,
        transport: TransportConfig,
        timeout: Duration,
        block: suspend (QuicConnection) -> R,
    ): QuicConnect<R>

    /** Binds a server on [host]:[port] with the certificate of [tls], or answers why not. */
    @InternalQuicApi
    suspend fun serve(
        port: Int,
        host: String,
        tls: QuicTlsConfig,
        options: QuicOptions,
    ): QuicServe<QuicListener>

    /** [serve], then [block] with the listener, which closes when [block] ends. */
    @InternalQuicApi
    suspend fun <R> serve(
        port: Int,
        host: String,
        tls: QuicTlsConfig,
        options: QuicOptions,
        block: suspend (QuicListener) -> R,
    ): QuicServe<R>

    /** Connects to [peer] over [channel], a datagram channel the caller bound and keeps. */
    @InternalQuicApi
    @ExperimentalDatagramApi
    suspend fun connectOver(
        channel: AddressedDatagramChannel,
        peer: QuicEndpoint,
        serverName: String,
        options: QuicOptions,
        timeout: Duration,
    ): QuicConnect<QuicConnection>

    /** Serves QUIC over [channel], a datagram channel the caller bound and keeps. */
    @InternalQuicApi
    @ExperimentalDatagramApi
    suspend fun serveOver(
        channel: AddressedDatagramChannel,
        tls: QuicTlsConfig,
        options: QuicOptions,
    ): QuicServe<QuicListener>
}
