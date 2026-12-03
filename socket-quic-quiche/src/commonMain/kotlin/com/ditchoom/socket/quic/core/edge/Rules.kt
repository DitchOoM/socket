package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.DatagramMaxAge
import com.ditchoom.socket.quic.DatagramOptions
import com.ditchoom.socket.quic.DatagramOverflow
import com.ditchoom.socket.quic.DatagramSupport
import com.ditchoom.socket.quic.HandshakePacing
import com.ditchoom.socket.quic.HandshakePolicy
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.KeepAlivePolicy
import com.ditchoom.socket.quic.LinkClass
import com.ditchoom.socket.quic.QuicCloseLinger
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.RttPrior
import com.ditchoom.socket.quic.core.conn.AgeBound
import com.ditchoom.socket.quic.core.conn.DatagramRule
import com.ditchoom.socket.quic.core.conn.EarlyDataRule
import com.ditchoom.socket.quic.core.conn.HandshakeBound
import com.ditchoom.socket.quic.core.conn.HandshakeRule
import com.ditchoom.socket.quic.core.conn.KeepAliveRule
import com.ditchoom.socket.quic.core.conn.Overflow
import com.ditchoom.socket.quic.core.conn.PtoRule
import com.ditchoom.socket.quic.core.conn.nearer
import com.ditchoom.socket.quic.core.conn.quicheHandOff
import com.ditchoom.socket.quic.core.life.CloseChoice
import com.ditchoom.socket.quic.core.life.DrainUntil
import com.ditchoom.socket.quic.core.time.Span
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlin.time.Duration

/**
 * The handshake rule of a client whose default network's first hop is [observed]. Its bound is the nearer of the
 * handshake policy's and the connect's [timeout], which bounds each candidate's handshake: the connection ends as a
 * handshake timeout at whichever passes first.
 */
internal fun clientHandshakeRule(
    options: QuicOptions,
    observed: LinkClass,
    timeout: Duration,
): HandshakeRule = handshakeRule(options, observed, HandshakeRule.priorOf(observed), HandshakeBound.of(timeout))

/** The handshake rule of a server: it cannot know a client's link, so its prior is RFC 9002's unless one is known. */
internal fun serverHandshakeRule(options: QuicOptions): HandshakeRule =
    handshakeRule(options, LinkClass.Unknown, HandshakeRule.RFC9002_PRIOR_NANOS, HandshakeBound.UntilClosed)

/**
 * What a close with NO_ERROR asks for, from [QuicOptions.closeLinger]: waiting for acknowledgement is limited to
 * [CloseChoice.DEFAULT_LIMIT_NANOS], waiting for the peer to its bound.
 */
internal fun closeChoiceOf(options: QuicOptions): CloseChoice =
    when (val linger = options.closeLinger) {
        is QuicCloseLinger.Immediate -> CloseChoice.Immediate(QuicError.NoError)
        is QuicCloseLinger.UntilAcknowledged -> CloseChoice.Graceful(CloseChoice.DEFAULT_LIMIT_NANOS, DrainUntil.Acknowledged)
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
 * The options a core endpoint of [role] configures quiche with. quiche's send queue is the short hand-off behind the
 * core's own ([quicheHandOff]); its receive queue is the one the options bound, which holds received datagrams until a
 * receive takes them, and whose drops the core counts. Its [QuicOptions.incomingStreams] is the role's own choice:
 * [IncomingStreams.ByRole] refuses on a client and accepts on a server.
 */
internal fun QuicOptions.forQuiche(role: QuicRole): QuicOptions {
    val incoming = incomingStreamsOf(incomingStreams, role)
    return when (val datagrams = datagrams) {
        is DatagramSupport.Disabled -> copy(incomingStreams = incoming)
        is DatagramSupport.Enabled -> {
            val handOff = carriedRuleOf(datagrams.options).quicheHandOff()
            copy(incomingStreams = incoming, datagrams = DatagramSupport.Enabled(datagrams.options.copy(sendQueueLen = handOff)))
        }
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

/** Whether a server accepts 0-RTT, from [QuicOptions.enableEarlyData]. */
internal fun earlyDataRuleOf(options: QuicOptions): EarlyDataRule =
    if (options.enableEarlyData) EarlyDataRule.Accepted else EarlyDataRule.Refused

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
