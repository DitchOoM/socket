package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.MigrationSupport
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import kotlin.time.Duration

/**
 * QUIC over Cloudflare quiche, on jvm, android, linux, macOS and iOS. Pass it where the contract asks for an engine:
 *
 * ```
 * connectQuic(Quiche, Dial("example.com", 443), Alpn(ApplicationProtocol("h3"))) { /* the connection is this */ }.orReturn { return it }
 * ```
 *
 * On js, wasmJs, tvOS and watchOS there is no quiche, and every call answers the typed refusal for the platform.
 */
object Quiche : QuicEngine {
    override val peerCertificates: PeerCertificateSupport get() = stackPeerCertificates

    /** quiche validates a new path and moves the connection onto it, on every platform that has quiche; where it has none no connection exists. */
    override val migration: MigrationSupport get() = MigrationSupport.Available

    override suspend fun connect(
        to: Dial,
        options: QuicClientOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection> = coreConnect(to, options, transport, timeout)

    override suspend fun serve(
        at: BindTo,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<QuicConnection>> = coreServe(at, tls, options, transport)

    override suspend fun serveEarly(
        at: BindTo,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<EarlyQuicConnection>> = coreServeEarly(at, tls, options, transport)

    /**
     * Connects to [peer] over [channel], which the caller bound and keeps. [transport] gives the connection's memory; no
     * [com.ditchoom.transport.DialCheck] is asked: the caller chose the address itself.
     */
    @ExperimentalDatagramApi
    suspend fun connectOver(
        channel: AnyPeerDatagramChannel,
        peer: SocketAddress,
        identity: Host,
        options: QuicClientOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection> = coreConnectOver(QuicOver.Channel(channel), peer, identity, options, transport, timeout)

    @ExperimentalDatagramApi
    suspend fun serveOver(
        channel: AnyPeerDatagramChannel,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<QuicConnection>> = coreServeOver(QuicOver.Channel(channel), tls, options, transport)

    /** [serveOver], accepting 0-RTT ([com.ditchoom.quic.EarlyData.Accepted]). */
    @ExperimentalDatagramApi
    suspend fun serveEarlyOver(
        channel: AnyPeerDatagramChannel,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<EarlyQuicConnection>> = coreServeEarlyOver(QuicOver.Channel(channel), tls, options, transport)

    /**
     * Connects to [peer] over [link], which the caller made and keeps: the loop reads and writes it itself, with no copy between. [local] is the
     * address QUIC names this end by. The link's [waits][DatagramLink.waits] must be [com.ditchoom.io.datagram.LinkWaits.Callbacks].
     */
    @ExperimentalDatagramApi
    suspend fun connectOver(
        link: DatagramLink,
        local: SocketAddress,
        peer: SocketAddress,
        identity: Host,
        options: QuicClientOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection> = coreConnectOver(QuicOver.Link(link, local), peer, identity, options, transport, timeout)

    /** [serveOver] of a channel, as [connectOver] of a link. */
    @ExperimentalDatagramApi
    suspend fun serveOver(
        link: DatagramLink,
        local: SocketAddress,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<QuicConnection>> = coreServeOver(QuicOver.Link(link, local), tls, options, transport)

    /** [serveOver] of a link, accepting 0-RTT. */
    @ExperimentalDatagramApi
    suspend fun serveEarlyOver(
        link: DatagramLink,
        local: SocketAddress,
        tls: QuicTlsConfig,
        options: QuicServerOptions,
        transport: TransportConfig,
    ): QuicServe<QuicListener<EarlyQuicConnection>> = coreServeEarlyOver(QuicOver.Link(link, local), tls, options, transport)

    /**
     * Suspends until the memory of the recordings that gather by [writes] is back with its factory
     * ([RecordingWrites.Gathered.bufferFactory]), which may be closed then. That is once every connection and listener that records by [writes]
     * has ended and every sink returned from what it was called with; a sink that never returns keeps the memory. Returns at once where
     * nothing records by [writes], so end the connections first. Equal writes share one memory: it is waited for whoever's recordings hold it.
     */
    suspend fun awaitMemoryBack(writes: RecordingWrites.Gathered) = coreMemoryBack(writes)

    override fun toString(): String = "Quiche"
}
