package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.DEFAULT_CONNECT_TIMEOUT
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import kotlin.time.Duration

/**
 * Connects to [to], racing every address its name resolves to (RFC 8305) or the endpoints it gives, and answers the connection
 * once its handshake completed, or why there is none: [QuicConnect.Refused] before the attempt sent a handshake, [QuicConnect.Failed] with
 * the end of the last attempt. No outcome is an exception; only a cancellation raises. Suspends, never blocks a
 * thread, and is safe from a main thread.
 *
 * The connection is the caller's to [close][QuicConnection.close]. [timeout] bounds the whole connect: resolving the
 * name, its setup and every candidate's handshake; past it the connect answers [QuicConnect.Failed] with
 * [QuicConnectionEnd.TimedOut.Handshake]. The peer may open streams as [QuicOptions.incomingStreams] says: none by
 * default on a client.
 */
internal suspend fun connectQuic(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig = TransportConfig.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
): QuicConnect<QuicConnection> = coreConnect(to, options, transport, timeout)

/**
 * [connectQuic], then [block] as the connection's block. When [block] ends, streams opened in the plain form that are
 * still open are reset with [QuicAbortCodes.writeCut] and stopped with [QuicAbortCodes.leftUnread], and the connection
 * closes: gracefully after a return; gracefully with NO_ERROR, within the options' close linger, after a cancellation (the work
 * will never finish, so its streams are cut, but the handler did not fail); at once with [QuicAbortCodes.handlerFailed]
 * after a throw. [block] did not run when the connect was refused.
 */
internal suspend fun <R> connectQuic(
    to: Dial,
    options: QuicClientOptions,
    transport: TransportConfig = TransportConfig.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> = coreConnect(to, options, transport, timeout, block)

/**
 * Binds a QUIC server at [at] with the certificate of [tls], and answers the listener, or why nothing is served:
 * [QuicServe.Refused] before any socket opened, [QuicServe.Failed] when the socket could not be opened. The default
 * [BindTo.Ephemeral] binds both families: IPv4 clients reach it at their mapped addresses. The listener is the caller's to
 * [close][QuicListener.close]. [QuicListener.port] says which port an ephemeral bind took. The peer may open streams as
 * [QuicOptions.incomingStreams] says: both kinds by default on a server.
 */
internal suspend fun serveQuic(
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    at: BindTo = BindTo.Ephemeral,
    transport: TransportConfig = TransportConfig.Default,
): QuicServe<QuicListener<QuicConnection>> = coreServe(at, tls, options, transport)

/** [serveQuic], then [block] with the listener, which closes when [block] ends. */
internal suspend fun <R> serveQuic(
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    at: BindTo = BindTo.Ephemeral,
    transport: TransportConfig = TransportConfig.Default,
    block: suspend (QuicListener<QuicConnection>) -> R,
): QuicServe<R> = coreServe(at, tls, options, transport, block)

/**
 * Connects to [peer] over [channel], a datagram channel the caller bound and keeps: the QUIC branch of a port it shares
 * with ICE and STUN (``share { claim(QuicClaim) }` of `:udp`), for direct peer-to-peer QUIC. One attempt, no race;
 * [identity] is the host presented and verified. The connection never closes [channel] and does not move off it by itself, so
 * closing the connection leaves the port serving everything else on it. GREASE of the fixed bit is off, since a greased
 * first byte lands in the DTLS and STUN ranges (RFC 9443 section 3). A channel carries one QUIC role at a time, a client
 * or a server: while one holds it, this is [QuicConnect.Refused] with [QuicRefusal.InUse.Channel]. Answers as
 * [connectQuic] does.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun connectQuic(
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    options: QuicClientOptions,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    transport: TransportConfig = TransportConfig.Default,
): QuicConnect<QuicConnection> = coreConnectOver(QuicOver.Channel(channel), peer, identity, options, transport, timeout)

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener never closes [channel]: closing it leaves the port serving everything else on it.
 * GREASE of the fixed bit is off, and the channel carries one QUIC role at a time, as for [connectQuic] over a channel.
 * Answers as [serveQuic] does.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun serveQuic(
    channel: AnyPeerDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    transport: TransportConfig = TransportConfig.Default,
): QuicServe<QuicListener<QuicConnection>> = coreServeOver(QuicOver.Channel(channel), tls, options, transport)
