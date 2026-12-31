package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AnyPeerDatagramChannel
import kotlin.time.Duration

// No QUIC on this platform: every connect and serve is refused with QuicRefusal.Platform.NoQuic.

internal actual suspend fun coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun <R> coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun coreServeEarly(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

internal actual suspend fun <R> coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreConnectOver(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = QuicConnect.Refused(QuicRefusal.Platform.NoQuic)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeEarlyOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>> = QuicServe.Refused(QuicRefusal.Platform.NoQuic)

/** Nothing records where nothing connects. */
internal actual suspend fun coreMemoryBack(writes: RecordingWrites.Gathered) = Unit

internal actual val stackPeerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
