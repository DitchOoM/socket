package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.AddressedDatagramChannel
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.SocketUnknownHostException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.core.edge.ConnectDeadline
import com.ditchoom.socket.quic.core.edge.CoreQuicConnection
import com.ditchoom.socket.quic.core.edge.connectOnTheCore
import com.ditchoom.socket.quic.core.edge.connectOverLent
import com.ditchoom.socket.quic.core.edge.serveOnTheCore
import com.ditchoom.socket.quic.core.edge.serveOverLent
import com.ditchoom.socket.quic.core.edge.setupLane
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.time.Duration

// The core's entry for :socket-quic-default, whose connectQuic and serveQuic applications call. Each connection and
// listener takes its memory from BufferFactory.network(), whose buffers quiche reads and writes in place. A connection
// outcome is answered as a value here; only a cancellation and a programming error raise.

/** Whether this platform can mint a [PeerCertificate], through the platform's own certificate backend. */
expect val corePeerCertificates: PeerCertificateSupport

/** `connectQuic` on the core: [peer]'s candidates raced, the winner handed out once its handshake completed. */
suspend fun connectQuicOnCore(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<QuicConnection> = connected(peer, options, transport, timeout)

/** `connectQuic`'s block form on the core; what [block] throws reaches the caller as it is. */
suspend fun <R> connectQuicOnCore(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
    block: suspend (QuicConnection) -> R,
): QuicConnect<R> =
    when (val connect = connected(peer, options, transport, timeout)) {
        is QuicConnect.NotConnected -> connect
        is QuicConnect.Connected -> QuicConnect.Connected(connect.value.asBlock(block), connect.race)
    }

/** `serveQuic` on the core; on the dual-stack wildcard `::` the port is owned for IPv4 as well ([Ipv4Half]). */
suspend fun serveQuicOnCore(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> = if (host == DUAL_STACK_WILDCARD) servedOnBothHalves(port, tls, options) else served(port, host, tls, options)

/**
 * A serve on `[::]:port` whose IPv4 half no other socket holds: the port is drawn from the IPv4 table first, and drawn
 * again, a bounded number of times, when the IPv6 half of a drawn port turns out to be taken.
 */
private suspend fun servedOnBothHalves(
    port: Int,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> {
    var draws = if (port == 0) WILDCARD_DRAWS else 1
    while (true) {
        val bindPort =
            when (val half = withContext(setupLane) { ipv4HalfOf(port) }) {
                is Ipv4Half.Free -> half.port
                is Ipv4Half.NotProbed -> half.port
                is Ipv4Half.Held -> return QuicServe.Failed(QuicSocketFault.OpenRefused(NativeSocketRefusal(SocketRefusal.EAddrInUse)))
            }
        val served = served(bindPort, DUAL_STACK_WILDCARD, tls, options)
        draws--
        if (draws == 0 || !inUse(served)) return served
    }
}

private fun inUse(served: QuicServe<QuicListener>): Boolean {
    val failed = served as? QuicServe.Failed ?: return false
    val fault = failed.fault as? QuicSocketFault.OpenRefused ?: return false
    val refused = fault.thrown as? NativeSocketRefusal ?: return false
    return refused.refusal == SocketRefusal.EAddrInUse
}

private suspend fun served(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> =
    try {
        serveOnTheCore(port, host, tls, options, BufferFactory.network())
    } catch (refused: QuicRefusedException) {
        QuicServe.Refused(refused.refusal)
    } catch (thrown: Exception) {
        when (val refusal = socketOpenRefusalOf(thrown)) {
            is SocketOpenRefusal.Refused -> QuicServe.Failed(refusal.fault)
            SocketOpenRefusal.NotARefusal -> throw thrown
        }
    }

private const val DUAL_STACK_WILDCARD = "::"

/** How many ephemeral ports a dual-stack wildcard serve draws before it answers the last bind's refusal. */
private const val WILDCARD_DRAWS = 8

/** `serveQuic`'s block form on the core: the listener closes when [block] ends, and what [block] throws reaches the caller. */
suspend fun <R> serveQuicOnCore(
    port: Int,
    host: String,
    tls: QuicTlsConfig,
    options: QuicOptions,
    block: suspend (QuicListener) -> R,
): QuicServe<R> =
    when (val serving = serveQuicOnCore(port, host, tls, options)) {
        is QuicServe.NotServing -> serving
        is QuicServe.Serving -> {
            val listener = serving.value
            try {
                QuicServe.Serving(block(listener))
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { listener.close() }
            }
        }
    }

/**
 * A raced connect on the core, its every outcome a value: the end of the last candidate's attempt (a refused server
 * certificate's with the check's reason), or no usable path for a name with no address or no route.
 */
private suspend fun connected(
    peer: QuicPeer,
    options: QuicOptions,
    transport: TransportConfig,
    timeout: Duration,
): QuicConnect<CoreQuicConnection> =
    answered {
        connectOnTheCore(peer, options, transport, ConnectDeadline.after(timeout), BufferFactory.network())
    }

/**
 * `connectQuic` over [channel] on the core: a channel the caller bound and keeps, such as the QUIC branch of a port it
 * shares with ICE and STUN (`MultiplexedUdpSocket.quic`). The connection dials [peer] once, presents [serverName], and
 * runs with GREASE of the fixed bit off (RFC 9443 section 3). It never closes [channel] and never moves off it: closing
 * the connection leaves the port serving everything else on it. A channel carries one QUIC role at a time: while a
 * connection or listener holds it, another connect or serve on it is refused with [QuicRefusal.InUse.Channel].
 */
@OptIn(ExperimentalDatagramApi::class)
suspend fun connectQuicOnCore(
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    options: QuicOptions,
    timeout: Duration,
): QuicConnect<QuicConnection> =
    answered {
        connectOverLent(channel, peer, serverName, options, ConnectDeadline.after(timeout), BufferFactory.network())
    }

/**
 * `serveQuic` over [channel] on the core: the listener reads and writes a channel the caller bound and keeps, runs with
 * GREASE of the fixed bit off, and never closes [channel]; closing the listener leaves the port serving everything else.
 * A channel carries one QUIC role at a time, as for [connectQuicOnCore] over a channel.
 */
@OptIn(ExperimentalDatagramApi::class)
suspend fun serveQuicOnCore(
    channel: AddressedDatagramChannel,
    tls: QuicTlsConfig,
    options: QuicOptions,
): QuicServe<QuicListener> =
    try {
        serveOverLent(channel, tls, options, BufferFactory.network())
    } catch (refused: QuicRefusedException) {
        QuicServe.Refused(refused.refusal)
    }

/** A connect on the core, its every outcome a value; see [connected]. */
private suspend fun answered(connect: suspend () -> QuicConnect<CoreQuicConnection>): QuicConnect<CoreQuicConnection> =
    try {
        connect()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: QuicCloseException) {
        QuicConnect.Failed(ended.end)
    } catch (refused: QuicRefusedException) {
        QuicConnect.Refused(refused.refusal)
    } catch (unknown: SocketUnknownHostException) {
        QuicConnect.Failed(QuicConnectionEnd.Network.NoUsablePath)
    } catch (unrouted: UnresolvedRouteSourceException) {
        QuicConnect.Failed(unroutedEnd(unrouted.reason))
    } catch (unpinned: PinnedRadioUnavailableException) {
        QuicConnect.Failed(QuicConnectionEnd.Network.NoUsablePath)
    } catch (thrown: Exception) {
        when (val refusal = socketOpenRefusalOf(thrown)) {
            is SocketOpenRefusal.Refused -> QuicConnect.Failed(QuicConnectionEnd.Network.SocketFailed(refusal.fault))
            SocketOpenRefusal.NotARefusal -> throw thrown
        }
    }

/** The end of a connect whose route probe failed for [reason]. */
@OptIn(InternalQuicApi::class)
internal fun unroutedEnd(reason: RouteProbeFailure): QuicConnectionEnd = QuicConnectionEnd.Network.NoUsablePath
