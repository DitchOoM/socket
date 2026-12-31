@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DEFAULT_CONNECT_TIMEOUT
import com.ditchoom.quic.EarlyData
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.answer
import com.ditchoom.quic.listenedOn
import com.ditchoom.quic.offering
import com.ditchoom.quic.rule
import com.ditchoom.quic.takenOnto
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.mayBind
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.OnePeerDatagramChannel
import kotlin.time.Duration

// QUIC over a datagram channel the caller bound and keeps. The channel is a `:udp` type, so these live with the engine that takes `:udp`, not in the contract.

/**
 * Connects to [peer] over [channel], a datagram channel the caller bound and keeps: the QUIC branch of a port it shares
 * with ICE and STUN (``share { claim(QuicClaim) }` of `:udp`), for direct peer-to-peer QUIC. One attempt, no race;
 * [identity] is the host presented and verified, [timeout] bounds the handshake. The connection belongs to this owner
 * and never closes [channel] and does not move off it by itself. GREASE of the fixed bit is off, since a greased first byte lands in the
 * DTLS and STUN ranges (RFC 9443 section 3). A channel carries one QUIC role at a time: while one holds it, this is
 * [com.ditchoom.quic.QuicRejected] with [com.ditchoom.quic.QuicRefusal.InUse.Channel]. [com.ditchoom.transport.ScopeEnded]
 * when this owner began to end.
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.connectQuic(
    engine: Quiche,
    channel: AnyPeerDatagramChannel,
    peer: SocketAddress,
    identity: Host,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection, NotOpened> {
    refusal()?.let { return Outcome.failed(it) }
    return engine
        .connectOver(channel, peer, identity, options.offering(alpn), config, timeout)
        .answer(alpn, Dialed.Endpoint(peer, Dial.Endpoints(peer, emptyList(), identity)))
        .fold({ connection -> takenOnto(connection, onThrow) }, { Outcome.failed(it) })
}

/**
 * Connects over [channel], a datagram channel to one peer that the caller opened and keeps, such as a UDP tunnel through a proxy: QUIC
 * inside it, end to end with the channel's peer. As the [connectQuic] over a channel to many peers otherwise.
 *
 * QUIC's first datagrams have 1,200 octets (RFC 9000 section 14.1), so the channel's
 * [maxPayload][com.ditchoom.io.datagram.Datagrams.maxPayload] must be no less; what it does not take is lost, and QUIC sends it again.
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.connectQuic(
    engine: Quiche,
    channel: OnePeerDatagramChannel,
    identity: Host,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection, NotOpened> = connectQuic(engine, ToOnePeer(channel), channel.peer, identity, alpn, options, timeout, onThrow)

/** [channel] as one to many peers, of which there is the one: every send goes to it, whoever it names. */
internal class ToOnePeer(
    val channel: OnePeerDatagramChannel,
) : AnyPeerDatagramChannel {
    /** The channel's own end where it says it; else an address of its peer's family that no host has: QUIC names the path by it and sends from none. */
    override val localAddress: SocketAddress =
        channel.localAddress.fold(
            { it },
            {
                when (channel.peer.ip) {
                    is IpAddress.V4 -> SocketAddress(NO_HOST_V4, channel.peer.port)
                    is IpAddress.V6 -> SocketAddress(NO_HOST_V6, channel.peer.port)
                }
            },
        )

    override val capabilities: DatagramCapabilities get() = channel.capabilities

    override val delivery: DatagramDelivery get() = channel.delivery

    override val maxPayload: ByteCount get() = channel.maxPayload

    override val isOpen: Boolean get() = channel.isOpen

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = channel.send(payload, options)

    override val inARow get() = channel.inARow

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = channel.receiveStep(handler)

    override fun close() = channel.close()

    private companion object {
        /** The IPv4 dummy address (RFC 7600). */
        val NO_HOST_V4 = IpAddress("192.0.0.8")

        /** Of the discard-only prefix (RFC 6666). */
        val NO_HOST_V6 = IpAddress("100::8")
    }
}

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener and its connections belong to this owner, and it never closes [channel]. GREASE of the
 * fixed bit is off, and the channel carries one QUIC role at a time, as for [connectQuic] over a channel. Answers as
 * [com.ditchoom.quic.bindQuic] does, and as it refuses a config that names its networks: [channel] is where its owner bound it.
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.bindQuic(
    engine: Quiche,
    channel: AnyPeerDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicServerOptions = QuicServerOptions.Default,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<QuicConnection>, NotBound> =
    boundOver(channel, onThrow) { engine.serveOver(channel, tls, options.offering(alpn), config) }

/** [bindQuic] over a channel, accepting 0-RTT, as [early] says: read [EarlyData.Accepted] first. */
@ExperimentalDatagramApi
suspend fun ConnectionScope.bindQuic(
    engine: Quiche,
    channel: AnyPeerDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    early: EarlyData.Accepted,
    options: QuicServerOptions = QuicServerOptions.Default,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<EarlyQuicConnection>, NotBound> =
    boundOver(channel, onThrow) { engine.serveEarlyOver(channel, tls, options.offering(alpn).withEarlyDataRule(early.rule), config) }

private suspend fun <C : QuicConnection> ConnectionScope.boundOver(
    channel: AnyPeerDatagramChannel,
    onThrow: OnThrow,
    serve: suspend () -> QuicServe<QuicListener<C>>,
): Outcome<QuicListener<C>, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    val at = BindTo.at(channel.localAddress.ip, channel.localAddress.port)
    config.mayBind(at).fold({ }, { return Outcome.failed(it) })
    return serve().answer(at).fold({ listener -> listenedOn(listener, onThrow) }, { Outcome.failed(it) })
}
