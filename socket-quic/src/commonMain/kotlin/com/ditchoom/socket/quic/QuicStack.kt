package com.ditchoom.socket.quic

import com.ditchoom.buffer.flow.AddressedDatagramChannel
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.trust.PeerCertificate
import com.ditchoom.socket.quic.trust.PeerCertificateSupport
import kotlin.time.Duration

// The QUIC stack of this platform: its core. On a platform
// with no QUIC every call is refused with QuicRefusal.Platform.NoQuic.

/** [connectQuic] on this platform's core. */
internal expect suspend fun coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection>

/** [connectQuic]'s block form on this platform's core. */
internal expect suspend fun <R> coreConnect(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R>

/** [serveQuic] on this platform's core. */
internal expect suspend fun coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener>

/** [serveQuic]'s block form on this platform's core. */
internal expect suspend fun <R> coreServe(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
    block: suspend (QuicListener) -> R,
): QuicServe<R>

/** [connectQuic] over a channel the caller lent, on this platform's core. */
@OptIn(ExperimentalDatagramApi::class)
internal expect suspend fun coreConnectOver(
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    options: QuicOptions,
    timeout: Duration,
): QuicConnect<QuicConnection>

/** [serveQuic] over a channel the caller lent, on this platform's core. */
@OptIn(ExperimentalDatagramApi::class)
internal expect suspend fun coreServeOver(
    channel: AddressedDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener>

/** Whether this platform's stack can mint a [PeerCertificate]. */
internal expect val stackPeerCertificates: PeerCertificateSupport
