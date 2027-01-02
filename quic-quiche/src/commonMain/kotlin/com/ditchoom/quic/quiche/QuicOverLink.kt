@file:OptIn(ExperimentalSansIoApi::class, EngineApi::class)
@file:MustUseReturnValues

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.DatagramLink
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
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.mayBind
import kotlin.time.Duration

// QUIC over a packet link of the caller's own: the loop reads and writes the link itself, with no copy between.

/**
 * Connects to [peer] over [over], a link the caller made and keeps ([DatagramLink]; its waits must be
 * [com.ditchoom.io.datagram.LinkWaits.Callbacks]). [local] is the address QUIC names this end of the link by; it need not be an address any host has.
 * One attempt, no race; [identity] is the host presented and verified, [timeout] bounds the handshake. The connection belongs to this owner
 * and never closes the link: the caller does, after the connection ended. A link carries one QUIC role at a time:
 * while one holds it, this is [com.ditchoom.quic.QuicRejected] with [com.ditchoom.quic.QuicRefusal.InUse.Channel]. A link whose waits the loop cannot serve is
 * [com.ditchoom.quic.QuicRefusal.Platform.LinkWaitNotServed].
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.connectQuic(
    engine: Quiche,
    over: DatagramLink,
    local: SocketAddress,
    peer: SocketAddress,
    identity: Host,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection, NotOpened> {
    refusal()?.let { return Outcome.failed(it) }
    return engine
        .connectOver(over, local, peer, identity, options.offering(alpn), config, timeout)
        .answer(alpn, Dialed.Endpoint(peer, Dial.Endpoints(peer, emptyList(), identity)))
        .fold({ connection -> takenOnto(connection, onThrow) }, { Outcome.failed(it) })
}

/**
 * Serves QUIC over [over], a link the caller made and keeps, which hears every peer that sends to it. The listener and its connections belong to this
 * owner, and it never closes the link. As [connectQuic] over a link for [local], the link's waits and the one role; answers as
 * [com.ditchoom.quic.bindQuic] does.
 */
@ExperimentalDatagramApi
suspend fun ConnectionScope.bindQuic(
    engine: Quiche,
    over: DatagramLink,
    local: SocketAddress,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicServerOptions = QuicServerOptions.Default,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<QuicConnection>, NotBound> =
    linkBound(local, onThrow) {
        engine.serveOver(over, local, tls, options.offering(alpn), config)
    }

/** [bindQuic] over a link, accepting 0-RTT, as [early] says: read [EarlyData.Accepted] first. */
@ExperimentalDatagramApi
suspend fun ConnectionScope.bindQuic(
    engine: Quiche,
    over: DatagramLink,
    local: SocketAddress,
    alpn: Alpn,
    tls: QuicTlsConfig,
    early: EarlyData.Accepted,
    options: QuicServerOptions = QuicServerOptions.Default,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<EarlyQuicConnection>, NotBound> =
    linkBound(local, onThrow) { engine.serveEarlyOver(over, local, tls, options.offering(alpn).withEarlyDataRule(early.rule), config) }

private suspend fun <C : QuicConnection> ConnectionScope.linkBound(
    local: SocketAddress,
    onThrow: OnThrow,
    serve: suspend () -> QuicServe<QuicListener<C>>,
): Outcome<QuicListener<C>, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    val at = BindTo.at(local.ip, local.port)
    config.mayBind(at).fold({ }, { return Outcome.failed(it) })
    return serve().answer(at).fold({ listener -> listenedOn(listener, onThrow) }, { Outcome.failed(it) })
}
