package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.Clocks
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.trace.LiveTraces
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AnyPeerDatagramChannel
import kotlin.time.Duration

// This platform's QUIC stack: the core of :quic.

internal actual suspend fun coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = connectQuicOnCore(to, options, transport, timeout)

internal actual suspend fun <R> coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> = connectQuicOnCore(to, options, transport, timeout, block)

internal actual suspend fun coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>> = serveQuicOnCore(at, tls, options, transport)

internal actual suspend fun coreServeEarly(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>> = serveEarlyQuicOnCore(at, tls, options, transport)

internal actual suspend fun <R> coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R> = serveQuicOnCore(at, tls, options, transport, block = block)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreConnectOver(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = connectQuicOnCore(channel, peer, identity, options, timeout, clocks = Clocks.System, transport = transport)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>> = serveQuicOnCore(channel, tls, options, transport)

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeEarlyOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>> = serveEarlyQuicOnCore(channel, tls, options, transport)

internal actual suspend fun coreMemoryBack(writes: RecordingWrites.Gathered) = LiveTraces.memoryBack(writes)

internal actual val stackPeerCertificates: PeerCertificateSupport get() = corePeerCertificates
