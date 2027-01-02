@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.Grease
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel

/**
 * A datagram channel the caller lent a connection or a server, such as the QUIC branch of a demultiplexed port that
 * ICE and STUN share, with the claim that makes this connect or serve its one QUIC user ([LentChannels], by the channel
 * object's identity: a wrapper and the channel it wraps are two channels to it). The core
 * receives from it and sends on it, and nothing more: there is no close here, so the caller's socket outlives every
 * connection on it, and the caller closes it when it is done. Direct peer-to-peer QUIC runs one QUIC role, a client or
 * a server, per channel.
 */
internal class LentChannel(
    private val channel: AnyPeerDatagramChannel,
    val claim: LentClaim,
) {
    /** The address the caller bound: the connection's own end of every path. */
    val local: SocketAddress get() = channel.localAddress

    /** Whether the caller's channel is still open: only its close ends a lent io. */
    fun isOpen(): Boolean = channel.isOpen

    /** Receives datagram after datagram, each lent to [each], until the caller's channel ends. */
    suspend fun receiveEach(each: (ReceivedDatagram) -> Unit): DatagramReceipt.Closed = channel.receiveEach { each(it) }

    /** Hands [payload] to the caller's channel for [to]: it never waits, and a datagram it does not take is dropped, as the network may. */
    fun send(
        payload: ReadBuffer,
        to: SocketAddress,
    ): DatagramSend = channel.send(to, payload)
}

/** Whose datagrams a lent channel's io hands its loop, and where a reply goes. */
internal sealed interface LentPeers {
    /**
     * A client's: its one peer's, in the channel's own family ([sendTo]) and as dialled ([dialled]); a datagram from
     * anywhere else is dropped and never reaches quiche. [key] is the peer as quiche knows it.
     */
    class One(
        val sendTo: SocketAddress,
        val dialled: SocketAddress,
        val key: PeerKey,
    ) : LentPeers

    /** A server's: every peer's. Each reply goes to the address quiche names. */
    data object Every : LentPeers
}

/**
 * The one peer of a client on [channel], dialled as [peer] ([key] as quiche knows it). On a dual-stack channel an IPv4
 * peer arrives and is sent to as its IPv4-mapped IPv6 address, which is the same peer: the mapped form is made once,
 * here.
 */
internal fun onePeerOn(
    channel: LentChannel,
    peer: SocketAddress,
    key: PeerKey,
): LentPeers.One = LentPeers.One(peer.onChannelAt(channel.local), peer, key)

/** This peer as a channel bound to [local] is asked to send to it: an IPv4 one by its IPv4-mapped address on an IPv6 channel. */
internal fun SocketAddress.onChannelAt(local: SocketAddress): SocketAddress =
    when (val ip = ip) {
        is IpAddress.V4 -> if (local.ip.family == IpFamily.V6) SocketAddress(ipv4Mapped(ip), port) else this
        is IpAddress.V6 -> this
    }

/** The socket a client on this ride's channel talks to [peer] on ([key] as quiche knows it), its slots from [factory]. */
internal fun ClientRide.Lent.socketTo(
    peer: SocketAddress,
    key: PeerKey,
    factory: BufferFactory,
): StackSocket.Lent = StackSocket.Lent(channel, onePeerOn(channel, peer, key), channel.local.toPeerKey(), factory)

/** Whether [source] is the client's one peer in either form it was made in at setup. */
internal fun LentPeers.One.isFrom(source: SocketAddress): Boolean = source == sendTo || source == dialled

/** [ip] as the IPv4-mapped IPv6 address (`::ffff:a.b.c.d`) a dual-stack socket names it by. */
private fun ipv4Mapped(ip: IpAddress.V4): IpAddress = IpAddress.V6(0L, IPV4_MAPPED_PREFIX or (ip.bits.toLong() and IPV4_MASK))

private const val IPV4_MAPPED_PREFIX = 0xffffL shl 32
private const val IPV4_MASK = 0xFFFFFFFFL

/**
 * The transport options a connection or a server runs with on a lent channel: GREASE of the fixed bit is off, since a
 * peer allowed to grease it sends short-header packets whose first byte lands in the DTLS and STUN ranges, which no
 * demultiplexer can classify (RFC 9443 section 3).
 */
internal fun QuicClientOptions.onLentChannel(): QuicClientOptions = withGrease(Grease.Omitted)

/** As a client's. */
internal fun QuicServerOptions.onLentChannel(): QuicServerOptions = withGrease(Grease.Omitted)

/** The options a connection on [this] ride runs with: on a lent channel, as [onLentChannel] says. */
internal fun ClientRide.optionsFor(options: QuicClientOptions): QuicClientOptions =
    when (this) {
        is ClientRide.OwnSocket, is ClientRide.PathFollowing -> options
        is ClientRide.Lent -> options.onLentChannel()
        // A link of the caller's is no port that a demultiplexer shares: nothing else is told apart from QUIC on it.
        is ClientRide.Given -> options
    }

/** Whether a connection on [this] ride judges its path's silence: never on a lent channel, which no move can leave. */
internal fun ClientRide.silenceOn(
    policy: ClientMigration,
    monitor: NetworkMonitor,
): Silence =
    when (this) {
        is ClientRide.OwnSocket, is ClientRide.PathFollowing -> silenceOf(policy, monitor)
        is ClientRide.Lent, is ClientRide.Given -> Silence.Off
    }

/** Runs [follow], which feeds the connection the network's changes, unless the ride is lent: its owner follows it. */
internal inline fun ClientRide.followsNetwork(follow: () -> Unit) =
    when (this) {
        is ClientRide.OwnSocket, is ClientRide.PathFollowing -> follow()
        is ClientRide.Lent, is ClientRide.Given -> Unit
    }
