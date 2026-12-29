@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DEFAULT_CONNECT_TIMEOUT
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.answer
import com.ditchoom.quic.listenedOn
import com.ditchoom.quic.offering
import com.ditchoom.quic.takenOnto
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.udp.AnyPeerDatagramChannel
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
    options: QuicOptions = QuicOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection> {
    refusal()?.let { return Outcome.failed(it) }
    return engine
        .connectOver(channel, peer, identity, options.offering(alpn), config, timeout)
        .answer(alpn, Dialed.Endpoint(peer, Dial.Endpoints(peer, emptyList(), identity)))
        .fold({ connection -> takenOnto(connection, onThrow) }, { Outcome.failed(it) })
}

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener and its connections belong to this owner, and it never closes [channel]. GREASE of the
 * fixed bit is off, and the channel carries one QUIC role at a time, as for [connectQuic] over a channel. Answers as
 * [com.ditchoom.quic.bindQuic] does.
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.bindQuic(
    engine: Quiche,
    channel: AnyPeerDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
): Outcome<QuicListener> {
    refusal()?.let { return Outcome.failed(it) }
    return engine
        .serveOver(channel, tls, options.offering(alpn), config)
        .answer(BindTo.at(channel.localAddress.ip, channel.localAddress.port))
        .fold({ listener -> listenedOn(listener, onThrow) }, { Outcome.failed(it) })
}
