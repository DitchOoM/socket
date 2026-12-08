package com.ditchoom.socket.quic

import com.ditchoom.buffer.flow.AddressedDatagramChannel
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.trust.PeerCertificateSupport
import kotlin.time.Duration

// No QUIC on this platform: every connect and serve is refused with QuicRefusal.Platform.NoQuic.

internal actual suspend fun coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun <R> coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun <R> coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
    block: suspend (QuicListener) -> R,
): QuicServe<R> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreConnectOver(
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    options: QuicOptions,
    timeout: Duration,
): QuicConnect<QuicConnection> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeOver(
    channel: AddressedDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

internal actual val stackPeerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
