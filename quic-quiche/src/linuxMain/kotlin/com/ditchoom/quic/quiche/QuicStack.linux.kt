package com.ditchoom.quic.quiche

import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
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

// This platform's QUIC stack: the core of :quic.

internal actual suspend fun coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = connectQuicOnCore(peer, options, transport, timeout)

internal actual suspend fun <R> coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> = connectQuicOnCore(peer, options, transport, timeout, block)

internal actual suspend fun coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> = serveQuicOnCore(port, host, tls, options, memory = leakedMemory())

internal actual suspend fun <R> coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
    block: suspend (QuicListener) -> R,
): QuicServe<R> = serveQuicOnCore(port, host, tls, options, block = block, memory = leakedMemory())

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreConnectOver(
    channel: AddressedDatagramChannel,
    peer: QuicCandidate,
    serverName: String,
    options: QuicOptions,
    timeout: Duration,
): QuicConnect<QuicConnection> = connectQuicOnCore(channel, peer, serverName, options, timeout, memory = leakedMemory())

@OptIn(ExperimentalDatagramApi::class)
internal actual suspend fun coreServeOver(
    channel: AddressedDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> = serveQuicOnCore(channel, tls, options, memory = leakedMemory())

internal actual val stackPeerCertificates: PeerCertificateSupport get() = corePeerCertificates
