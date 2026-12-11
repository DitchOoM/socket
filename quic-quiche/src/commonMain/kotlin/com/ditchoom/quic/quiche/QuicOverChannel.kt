package com.ditchoom.quic.quiche

import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DEFAULT_CONNECT_TIMEOUT
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.answer
import com.ditchoom.quic.offering
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AddressedDatagramChannel
import kotlin.time.Duration

// QUIC over a datagram channel the caller bound and keeps. The channel is a `:udp` type, so these live with the engine that takes `:udp`, not in the contract.

/**
 * Connects to [peer] over [channel], a datagram channel the caller bound and keeps: the QUIC branch of a port it shares
 * with ICE and STUN (`MultiplexedUdpSocket.quic` of `:udp`), for direct peer-to-peer QUIC. One attempt, no race;
 * [serverName] is the identity presented and verified, [timeout] bounds the handshake. The connection never closes
 * [channel] and cannot move off it. GREASE of the fixed bit is off, since a greased first byte lands in the DTLS and
 * STUN ranges (RFC 9443 section 3). A channel carries one QUIC role at a time: while one holds it, this is
 * [QuicRejected] with [QuicRefusal.InUse.Channel].
 */
@ExperimentalDatagramApi
suspend fun QuicConnection.Companion.connect(
    engine: Quiche,
    channel: AddressedDatagramChannel,
    peer: QuicCandidate,
    serverName: String,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
): Outcome<QuicConnection> = engine.connectOver(channel, peer, serverName, options.offering(alpn), timeout).answer(alpn)

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener never closes [channel]. GREASE of the fixed bit is off, and the channel carries one
 * QUIC role at a time, as for [connect] over a channel. Answers as [bind] does.
 */
@ExperimentalDatagramApi
suspend fun QuicListener.Companion.bind(
    engine: Quiche,
    channel: AddressedDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
): Outcome<QuicListener> = engine.serveOver(channel, tls, options.offering(alpn)).answer(channel.localAddress.port)
