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
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AnyPeerDatagramChannel
import kotlin.time.Duration

// The QUIC stack of this platform: its core. On a platform
// with no QUIC every call is refused with QuicRefusal.Platform.NoQuic.

/** [connectQuic] on this platform's core. */
internal expect suspend fun coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection>

/** [connectQuic]'s block form on this platform's core. */
internal expect suspend fun <R> coreConnect(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R>

/** [serveQuic] on this platform's core. */
internal expect suspend fun coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>>

/** [coreServe], accepting 0-RTT. */
internal expect suspend fun coreServeEarly(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>>

/** [serveQuic]'s block form on this platform's core. */
internal expect suspend fun <R> coreServe(
    at: BindTo,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R>

/** [connectQuic] over a channel the caller lent, on this platform's core. */
@OptIn(ExperimentalDatagramApi::class)
internal expect suspend fun coreConnectOver(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection>

/** [serveQuic] over a channel the caller lent, on this platform's core. */
@OptIn(ExperimentalDatagramApi::class)
internal expect suspend fun coreServeOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<QuicConnection>>

/** [coreServeOver], accepting 0-RTT. */
@OptIn(ExperimentalDatagramApi::class)
internal expect suspend fun coreServeEarlyOver(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig,
): QuicServe<QuicListener<EarlyQuicConnection>>

/** Suspends until the memory of the recordings that gather by [writes] went back to its factory. */
internal expect suspend fun coreMemoryBack(writes: RecordingWrites.Gathered)

/** Whether this platform's stack can mint a [PeerCertificate]. */
internal expect val stackPeerCertificates: PeerCertificateSupport
