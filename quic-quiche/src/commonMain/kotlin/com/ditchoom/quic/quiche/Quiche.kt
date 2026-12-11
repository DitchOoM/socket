package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEndpoint
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AddressedDatagramChannel
import kotlin.time.Duration

/**
 * QUIC over Cloudflare quiche, on jvm, android, linux, macOS and iOS. Pass it where the contract asks for an engine:
 *
 * ```
 * val connection = QuicConnection.connect(Quiche, "example.com", 443, Alpn(ApplicationProtocol.H3)).orReturn { return it }
 * ```
 *
 * On js, wasmJs, tvOS and watchOS there is no quiche, and every call answers the typed refusal for the platform.
 */
object Quiche : QuicEngine {
    override val peerCertificates: PeerCertificateSupport get() = stackPeerCertificates

    override suspend fun connect(
        peer: QuicPeer,
        options: QuicOptions,
        transport: TransportConfig,
        timeout: Duration,
    ): QuicConnect<QuicConnection> = coreConnect(peer, options, transport, timeout)

    override suspend fun <R> connect(
        peer: QuicPeer,
        options: QuicOptions,
        transport: TransportConfig,
        timeout: Duration,
        block: suspend (QuicConnection) -> R,
    ): QuicConnect<R> = coreConnect(peer, options, transport, timeout, block)

    override suspend fun serve(
        port: Int,
        host: String,
        tls: QuicTlsConfig,
        options: QuicOptions,
    ): QuicServe<QuicListener> = coreServe(port, host, tls, options)

    override suspend fun <R> serve(
        port: Int,
        host: String,
        tls: QuicTlsConfig,
        options: QuicOptions,
        block: suspend (QuicListener) -> R,
    ): QuicServe<R> = coreServe(port, host, tls, options, block)

    @ExperimentalDatagramApi
    override suspend fun connectOver(
        channel: AddressedDatagramChannel,
        peer: QuicEndpoint,
        serverName: String,
        options: QuicOptions,
        timeout: Duration,
    ): QuicConnect<QuicConnection> = coreConnectOver(channel, peer, serverName, options, timeout)

    @ExperimentalDatagramApi
    override suspend fun serveOver(
        channel: AddressedDatagramChannel,
        tls: QuicTlsConfig,
        options: QuicOptions,
    ): QuicServe<QuicListener> = coreServeOver(channel, tls, options)

    override fun toString(): String = "Quiche"
}
