package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEndpoint
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.serveQuic
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AddressedDatagramChannel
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
