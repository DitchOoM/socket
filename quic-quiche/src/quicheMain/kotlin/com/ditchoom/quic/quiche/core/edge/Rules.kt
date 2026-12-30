package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Span
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.DatagramMaxAge
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramOverflow
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.conn.AgeBound
import com.ditchoom.quic.quiche.core.conn.DatagramRule
import com.ditchoom.quic.quiche.core.conn.HandshakeBound
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.conn.KeepAliveRule
import com.ditchoom.quic.quiche.core.conn.Overflow
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.quic.quiche.core.conn.nearer
import com.ditchoom.quic.quiche.core.conn.quicheHandOff
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.RttPrior
import kotlin.time.Duration

/**
 * The handshake rule of a client whose default network's first hop is [observed]. Its bound is the nearer of the
 * handshake policy's and the connect's [timeout], which bounds each candidate's handshake: the connection ends as a
 * handshake timeout at whichever passes first.
 */
internal fun clientHandshakeRule(
    options: QuicClientOptions,
    observed: LinkClass,
    timeout: Duration,
): HandshakeRule = handshakeRule(options, observed, HandshakeRule.priorOf(observed), HandshakeBound.of(timeout))

/** The handshake rule of a server: it cannot know a client's link, so its prior is RFC 9002's unless one is known. */
internal fun serverHandshakeRule(options: QuicServerOptions): HandshakeRule =
    handshakeRule(options, LinkClass.Unknown, HandshakeRule.RFC9002_PRIOR_NANOS, HandshakeBound.UntilClosed)

/**
 * What a close with NO_ERROR asks for, from [QuicOptions.closeLinger]: waiting for acknowledgement is limited to
 * [CloseChoice.DEFAULT_LIMIT_NANOS], waiting for the peer to its bound.
 */
internal fun closeChoiceOf(options: QuicOptions): CloseChoice =
    when (val linger = options.closeLinger) {
        is QuicCloseLinger.Immediate -> CloseChoice.Immediate(QuicError.NoError)
        is QuicCloseLinger.UntilAcked -> CloseChoice.Graceful(CloseChoice.DEFAULT_LIMIT_NANOS, DrainUntil.Acknowledged)
        is QuicCloseLinger.UntilPeerDone -> CloseChoice.Graceful(linger.bound.inWholeNanoseconds, DrainUntil.PeerDone)
    }

/** Whether connections of an endpoint carry RFC 9221 datagrams, from [QuicOptions.datagrams]. */
internal fun datagramRuleOf(options: QuicOptions): DatagramRule =
    when (val datagrams = options.datagrams) {
        is DatagramSupport.Disabled -> DatagramRule.Off
        is DatagramSupport.Enabled -> carriedRuleOf(datagrams.options)
    }

private fun carriedRuleOf(datagrams: DatagramOptions): DatagramRule.On =
    DatagramRule.On(
        datagrams.recvQueueLen,
        ageBoundOf(datagrams.incomingMaxAge),
        datagrams.sendQueueLen,
        overflowOf(datagrams.overflow),
        ageBoundOf(datagrams.outgoingMaxAge),
    )

private fun ageBoundOf(age: DatagramMaxAge): AgeBound =
    when (age) {
        is DatagramMaxAge.Unbounded -> AgeBound.Unbounded
        is DatagramMaxAge.Within -> AgeBound.Within(Span(age.age.inWholeNanoseconds))
    }

private fun overflowOf(overflow: DatagramOverflow): Overflow =
    when (overflow) {
        is DatagramOverflow.RefuseNew -> Overflow.RefuseNew
        is DatagramOverflow.EvictOldest -> Overflow.EvictOldest
    }

/**
 * The options a client configures quiche with. quiche's send queue is the short hand-off behind the
 * core's own ([quicheHandOff]); its receive queue is the one the options bound, which holds received datagrams until a
 * receive takes them, and whose drops the core counts. Its [QuicOptions.incomingStreams] is the role's own choice:
 * [IncomingStreams.ByRole] refuses on a client and accepts on a server.
 */
internal fun QuicClientOptions.forQuiche(): QuicClientOptions =
    withIncomingStreams(incomingStreamsOf(incomingStreams, QuicRole.Client)).withDatagrams(datagrams.handedToQuiche())

/** The options a server configures quiche with, as a client's. */
internal fun QuicServerOptions.forQuiche(): QuicServerOptions =
    withIncomingStreams(incomingStreamsOf(incomingStreams, QuicRole.Server)).withDatagrams(datagrams.handedToQuiche())

private fun DatagramSupport.handedToQuiche(): DatagramSupport =
    when (this) {
        is DatagramSupport.Disabled -> this
        is DatagramSupport.Enabled ->
            when (val length = DatagramQueueLength.of(carriedRuleOf(options).quicheHandOff())) {
                is DatagramQueueLength.Made.Ok -> DatagramSupport.Enabled(options.withSendQueueLen(length.length))
                is DatagramQueueLength.Made.NotPositive -> this
            }
    }

/** What [choice] advertises on a core endpoint of [role]. */
internal fun incomingStreamsOf(
    choice: IncomingStreams,
    role: QuicRole,
): IncomingStreams =
    when (choice) {
        is IncomingStreams.Refuse, is IncomingStreams.Accept -> choice
        is IncomingStreams.ByRole ->
            when (role) {
                QuicRole.Client -> IncomingStreams.Refuse
                QuicRole.Server -> IncomingStreams.Accept()
            }
    }

/** Whether idle connections of an endpoint are pinged, from [QuicOptions.keepAlive]. */
internal fun keepAliveRuleOf(options: QuicOptions): KeepAliveRule =
    when (val keepAlive = options.keepAlive) {
        is KeepAlivePolicy.Off -> KeepAliveRule.Off
        is KeepAlivePolicy.Every -> KeepAliveRule.Every(keepAlive.interval.inWholeNanoseconds)
    }

/** Whether a server accepts 0-RTT, from [QuicServerOptions.earlyData]. */
internal fun earlyDataRuleOf(options: QuicServerOptions): ServerEarlyData = options.earlyData

/** The link class of a network the monitor identified; a VPN, another kind or no identity is [LinkClass.Unknown]. */
internal fun linkClassOf(id: NetworkId): LinkClass =
    when (id) {
        is NetworkId.Unidentified -> LinkClass.Unknown
        is NetworkId.KindOnly -> linkClassOf(id.kind)
        is NetworkId.Link -> linkClassOf(id.kind)
    }

private fun linkClassOf(kind: NetworkKind): LinkClass =
    when (kind) {
        is NetworkKind.Ethernet -> LinkClass.Ethernet
        is NetworkKind.Wifi -> LinkClass.Wifi
        is NetworkKind.Cellular -> LinkClass.Cellular
        is NetworkKind.Vpn, is NetworkKind.Other -> LinkClass.Unknown
    }

private fun handshakeRule(
    options: QuicOptions,
    observed: LinkClass,
    observedPriorNanos: Long,
    connect: HandshakeBound,
): HandshakeRule {
    val bound =
        when (val policy = options.handshakePolicy) {
            is HandshakePolicy.Bounded -> HandshakeBound.of(policy.bound)
            is HandshakePolicy.UntilClosed -> HandshakeBound.UntilClosed
        }.nearer(connect)
    return when (val pacing = options.handshakePacing) {
        is HandshakePacing.Rfc9002 -> HandshakeRule(PtoRule.Rfc9002, bound, observed)
        is HandshakePacing.Adaptive -> {
            val floor = pacing.floor.inWholeNanoseconds
            when (val prior = pacing.prior) {
                is RttPrior.FromLink -> HandshakeRule.adaptive(observedPriorNanos, floor, bound, observed)
                is RttPrior.OfLink -> HandshakeRule.adaptive(HandshakeRule.priorOf(prior.link), floor, bound, prior.link)
                is RttPrior.Known -> HandshakeRule.adaptive(prior.rtt.inWholeNanoseconds, floor, bound, observed)
            }
        }
    }
}
