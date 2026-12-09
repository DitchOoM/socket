@file:MustUseReturnValues

package com.ditchoom.socket.quic

import com.ditchoom.outcome.Outcome
import com.ditchoom.socket.ConnectionDsl
import com.ditchoom.socket.ConnectionFailureReason
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.NoCommonProtocol
import com.ditchoom.socket.NotBound
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.Unreachable
import com.ditchoom.socket.Untrusted
import com.ditchoom.socket.udp.AddressedDatagramChannel
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import kotlin.time.Duration

/**
 * Connects to [host]:[port] offering [alpn], racing every address the name resolves to (RFC 8305), and answers the
 * connection once its handshake completed, or why there is none, in the leaves a TCP connect answers: [QuicRejected]
 * before any socket opened (an option this platform cannot honour); [Untrusted] (the server's certificate);
 * [NoCommonProtocol] (the server took none of [alpn]); [EarlyDataRefused]; or [Unreachable] (no such name, no route,
 * refused, no answer in time, a handshake that failed). Only a cancellation raises. Suspends, never blocks a thread, and
 * is safe from a main thread.
 *
 * The connection is the caller's to [close][QuicConnection.close]. [TransportConfig.connectTimeout] of [config] bounds
 * the whole connect: resolving the name, its setup and every candidate's handshake; past it the connect answers
 * [Unreachable] with [ConnectionFailureReason.Timeout]. The peer may open streams as
 * [QuicOptions.incomingStreams] says: none by default on a client.
 */
suspend fun QuicConnection.Companion.connect(
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> = connect(QuicPeer.Named(host, port), alpn, options, config)

/** [connect] to [peer]: a name, or an explicit candidate set for one identity, paced by [TransportConfig.connectPacing]. */
suspend fun QuicConnection.Companion.connect(
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> = connectQuic(peer, options.offering(alpn), config, config.connectTimeout).answer(alpn)

/**
 * [connect], then [block] with the connection as its receiver. When [block] ends, streams opened in the plain form that
 * are still open are reset with [QuicAbortCodes.writeCut] and stopped with [QuicAbortCodes.leftUnread], and the
 * connection closes: gracefully after a return, at once after a throw (which goes on to the caller). The failure is
 * only the connect's; [block] did not run then. What [block] answers is its own value, never flattened into the result.
 */
suspend fun <R> QuicConnection.Companion.connect(
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    block: @ConnectionDsl suspend QuicConnection.() -> R,
): Outcome<R> = connect(QuicPeer.Named(host, port), alpn, options, config, block)

/** [connect]'s block form to [peer]. */
suspend fun <R> QuicConnection.Companion.connect(
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    block: @ConnectionDsl suspend QuicConnection.() -> R,
): Outcome<R> = connectQuic(peer, options.offering(alpn), config, config.connectTimeout) { it.block() }.answer(alpn)

/**
 * Connects to [peer] over [channel], a datagram channel the caller bound and keeps: the QUIC branch of a port it shares
 * with ICE and STUN (`MultiplexedUdpSocket.quic` of `:socket-udp`), for direct peer-to-peer QUIC. One attempt, no race;
 * [serverName] is the identity presented and verified, [timeout] bounds the handshake. The connection never closes
 * [channel] and cannot move off it. GREASE of the fixed bit is off, since a greased first byte lands in the DTLS and
 * STUN ranges (RFC 9443 section 3). A channel carries one QUIC role at a time: while one holds it, this is
 * [QuicRejected] with [QuicRefusal.InUse.Channel].
 */
@ExperimentalDatagramApi
suspend fun QuicConnection.Companion.connect(
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
): Outcome<QuicConnection> = connectQuic(channel, peer, serverName, options.offering(alpn), timeout).answer(alpn)

/**
 * Binds a QUIC server on [host]:[port] offering [alpn] with the certificate of [tls], and answers the listener, or why
 * nothing is served: [QuicRejected] before any socket opened, [NotBound] when the socket could not be opened. The
 * default host `::` binds both families: IPv4 clients reach it at their mapped addresses. The listener is the caller's
 * to [close][QuicListener.close]. Port 0 takes an ephemeral port; [QuicListener.port] says which. The peer may open
 * streams as [QuicOptions.incomingStreams] says: both kinds by default on a server.
 */
suspend fun QuicListener.Companion.bind(
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
): Outcome<QuicListener> = serveQuic(tls, options.offering(alpn), port, host).answer(port)

/** [bind], then [block] with the listener as its receiver; the listener closes when [block] ends. */
suspend fun <R> QuicListener.Companion.bind(
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    block: @ConnectionDsl suspend QuicListener.() -> R,
): Outcome<R> = serveQuic(tls, options.offering(alpn), port, host) { it.block() }.answer(port)

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener never closes [channel]. GREASE of the fixed bit is off, and the channel carries one
 * QUIC role at a time, as for [connect] over a channel. Answers as [bind] does.
 */
@ExperimentalDatagramApi
suspend fun QuicListener.Companion.bind(
    channel: AddressedDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
): Outcome<QuicListener> = serveQuic(channel, tls, options.offering(alpn)).answer(channel.localAddress.port)

private fun QuicOptions.offering(alpn: Alpn): QuicOptions = copy(applicationProtocols = alpn.protocols)

@OptIn(InternalSocketApi::class)
private fun <T> QuicConnect<T>.answer(alpn: Alpn): Outcome<T> =
    when (this) {
        is QuicConnect.Connected -> Outcome.ok(value)
        is QuicConnect.Refused -> Outcome.failed(QuicRejected(refusal))
        QuicConnect.NameNotFound -> Outcome.failed(Unreachable(ConnectionFailureReason.UnknownHost))
        is QuicConnect.Failed -> Outcome.failed(end.dialFailure(alpn.protocols))
    }

private fun <T> QuicServe<T>.answer(port: Int): Outcome<T> =
    when (this) {
        is QuicServe.Serving -> Outcome.ok(value)
        is QuicServe.Refused -> Outcome.failed(QuicRejected(refusal))
        is QuicServe.Failed -> Outcome.failed(fault.notBound(port))
    }
