@file:OptIn(com.ditchoom.buffer.flow.ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.AddressFamily
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.FlightSize
import com.ditchoom.socket.quic.core.conn.probing
import com.ditchoom.socket.quic.core.loop.RunningLoop
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.core.udp.SocketPeer
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.quic.tuning.UdpBatching
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** Where a client's first socket goes: the peer, the route to it, and what bounds the open. */
internal class FirstSocketAsk(
    val host: String,
    val port: Int,
    val peer: SocketAddress,
    val peerKey: PathKey,
    val route: UdpSocketChannelFactory,
    val routeSource: suspend (UdpSocketChannelFactory) -> RouteSource,
    val deadline: ConnectDeadline,
)

/**
 * Opens a client's first socket on [ride], on the setup lane. On the default route it is bound to the address the route
 * to the peer leaves from; pinned ([FirstPin.Radio]) it is bound to the wildcard of the peer's family and pinned to the
 * radio's network before it binds, whatever the default route is.
 */
internal suspend fun openClientSocket(
    ride: ClientRide,
    ask: FirstSocketAsk,
    pin: FirstPin,
    running: RunningLoop,
    memory: EdgeMemory,
    buffers: SocketBuffers,
    batching: UdpBatching,
    access: AccessGuard,
    factory: BufferFactory,
): StackSocket =
    when (ride) {
        is ClientRide.OwnSocket -> {
            val bindHost =
                when (pin) {
                    is FirstPin.Radio -> anyHostFor(ask.peer)
                    is FirstPin.Default -> routeHost(ask, access)
                }
            val bind = UdpSocket.resolve(bindHost, 0).toPathKey()
            openStackSocket(running.io, memory, bind, SocketPeer.Connected(ask.peerKey), buffers, batching, CLIENT_BATCH, pin)
        }
        is ClientRide.NetworkFramework -> {
            val opened = keptWithin(ask.deadline.remaining(), StackSocket::close) { ride.connector.connect(ask.host, ask.port, pin) }
            when (opened) {
                is Kept.Got -> opened.value
                is Kept.Late -> {
                    val late = ask.deadline.passedBeforeAnySend(QuicPreSendHold.OpeningSocket)
                    raise(Raised.ConnEnded(late), QuicCloseCircumstance.HandshakeFailed)
                }
            }
        }
        is ClientRide.Lent -> ride.socketTo(ask.peer, ask.peerKey, factory)
    }

/** What a bounded open came to. */
internal sealed interface Kept<out T> {
    /** [value] is the caller's. */
    class Got<T>(
        val value: T,
    ) : Kept<T>

    /** The bound passed before anything was opened; nothing was. */
    data object Late : Kept<Nothing>
}

/**
 * Runs [open] for at most [bound]. What it returns is held the moment it returns, so the bound passing or the caller's
 * cancellation as it returns never drops it: it is the caller's, or [release]d when the caller is cancelled.
 */
internal suspend fun <T> keptWithin(
    bound: Duration,
    release: (T) -> Unit,
    open: suspend () -> T,
): Kept<T> {
    var held: Kept<T> = Kept.Late
    try {
        withTimeoutOrNull(bound) { held = Kept.Got(open()) }
        return held.also { held = Kept.Late }
    } finally {
        when (val left = held) {
            is Kept.Got -> release(left.value)
            is Kept.Late -> Unit
        }
    }
}

/** The address the route to the peer leaves from, or the wildcard where the platform picks it. */
private suspend fun routeHost(
    ask: FirstSocketAsk,
    access: AccessGuard,
): String {
    val turn = access.probing(ask.peerKey)
    return when (val source = ask.routeSource(ask.route)) {
        is RouteSource.Resolved -> source.host
        is RouteSource.PlatformAssigned -> anyHostFor(ask.peer)
        is RouteSource.Unresolved -> raise(unresolved(source.reason, ask.peerKey, access, turn), QuicCloseCircumstance.HandshakeFailed)
    }
}

/** The wildcard of [peer]'s family: an IPv6 peer needs an IPv6 socket on the native stack. */
internal fun anyHostFor(peer: SocketAddress): String = if (peer.family == AddressFamily.IPv6) "::" else "0.0.0.0"

/** The most datagrams one batch of a client socket carries. */
internal const val CLIENT_BATCH = 64

/** The largest datagram a core socket receives, as the loop sizes its receive buffers. */
internal const val MAX_DATAGRAM = com.ditchoom.socket.quic.core.loop.MAX_DATAGRAM

/** A client connection's flight recording unless the connect asks for another size: enough for a walk's handshakes. */
internal val CLIENT_FLIGHT = FlightSize(records = 2048)
