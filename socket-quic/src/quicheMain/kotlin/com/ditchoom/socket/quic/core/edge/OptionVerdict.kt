package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.DatagramMaxAge
import com.ditchoom.socket.quic.DatagramOptions
import com.ditchoom.socket.quic.DatagramOverflow
import com.ditchoom.socket.quic.DatagramSupport
import com.ditchoom.socket.quic.HandshakePolicy
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.NetworkMonitorSource
import com.ditchoom.socket.quic.QuicCloseLinger
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.StreamOpenPolicy
import com.ditchoom.socket.quic.Tracing
import com.ditchoom.socket.quic.core.conn.MIN_SEND_DEPTH
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.session.QuicSessionStore
import com.ditchoom.socket.quic.trace.QlogDeclaration
import com.ditchoom.socket.quic.trust.AppleTrustSource
import com.ditchoom.socket.quic.tuning.CongestionControl
import com.ditchoom.socket.quic.tuning.HandshakePacing
import com.ditchoom.socket.quic.tuning.Pacing
import com.ditchoom.socket.quic.tuning.UdpBatching

/** What the core does with a connect's or serve's options: honours all of them, or refuses the first it cannot honour. */
internal sealed interface OptionVerdict {
    data object Honoured : OptionVerdict

    /** A value of an option, refused for [refusal]. */
    class Refused(
        val refusal: QuicRefusal,
    ) : OptionVerdict
}

/**
 * The core's verdict on the values of [options]: pure, so it runs on the caller's thread before anything is made or opened.
 *
 * Every option with a closed set of values is decided by an exhaustive `when`, so a value added to one cannot compile
 * until it is decided here: honoured, or refused with the [QuicRefusal] of that value.
 */
internal fun verdictOn(
    options: QuicOptions,
    standby: StandbySource = standbySourceOfThisRuntime,
    radios: RadioSource = radioSourceOfThisRuntime,
): OptionVerdict =
    firstRefused(
        migrationVerdict(options.migration, radios),
        streamOpenVerdict(options.streamOpenPolicy),
        standbyVerdict(options.standbyLink, options.migration, standby),
        earlyDataVerdict(options.resumption, options.applicationProtocols),
        transportVerdict(options),
    )

private fun firstRefused(vararg verdicts: OptionVerdict): OptionVerdict =
    verdicts.firstOrNull { it !is OptionVerdict.Honoured } ?: OptionVerdict.Honoured

private fun refused(refusal: QuicRefusal) = OptionVerdict.Refused(refusal)

/** A stream open waits for the peer's stream credit until the connection ends, or until the policy's bound passes. */
private fun streamOpenVerdict(policy: StreamOpenPolicy): OptionVerdict =
    when (policy) {
        is StreamOpenPolicy.UntilClosed, is StreamOpenPolicy.Bounded -> OptionVerdict.Honoured
    }

/**
 * A standby link is held only by a connection that moves on its own ([MigrationPolicy.Automatic]), where the runtime has
 * one to hold ([StandbySource.Holdable]) and the platform has not refused it; a change asked later answers the same.
 */
private fun standbyVerdict(
    link: StandbyLink,
    migration: MigrationPolicy,
    standby: StandbySource,
): OptionVerdict =
    when (link) {
        is StandbyLink.OnDemand -> OptionVerdict.Honoured
        is StandbyLink.KeepCellularReady ->
            when (migration) {
                is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Pinned ->
                    refused(
                        QuicRefusal.Platform.StandbyLinkNotHeld,
                    )
                is MigrationPolicy.Automatic ->
                    when (standby) {
                        is StandbySource.None -> refused(QuicRefusal.Platform.StandbyLinkNotHeld)
                        is StandbySource.Holdable ->
                            when (val standing = standby.standing()) {
                                is Standing.Grantable -> OptionVerdict.Honoured
                                is Standing.Refused -> refused(standing.refusal)
                            }
                    }
            }
    }

/**
 * A connect sending 0-RTT offers only its ticket's protocol, so [applicationProtocols] must list it: otherwise the connection
 * would speak a protocol the caller did not ask for. Every other resumption offers [applicationProtocols] as they are.
 */
private fun earlyDataVerdict(
    resumption: QuicResumption,
    applicationProtocols: List<ApplicationProtocol>,
): OptionVerdict =
    when (resumption) {
        is QuicResumption.None, is QuicResumption.Resume -> OptionVerdict.Honoured
        is QuicResumption.ResumeWithEarlyData ->
            if (resumption.ticket.protocol in applicationProtocols) {
                OptionVerdict.Honoured
            } else {
                refused(QuicRefusal.Option.EarlyData.ProtocolNotOffered(resumption.ticket.protocol, applicationProtocols))
            }
    }

/** The options whose every value the core honours, each decided on its own so that a new value is decided too. */
private fun transportVerdict(options: QuicOptions): OptionVerdict {
    when (options.congestionControl) {
        is CongestionControl.Reno, is CongestionControl.Cubic, is CongestionControl.Bbr2 -> Unit
    }
    when (options.pacing) {
        is Pacing.Disabled, is Pacing.Unlimited, is Pacing.Limited -> Unit
    }
    when (options.closeLinger) {
        is QuicCloseLinger.Immediate, is QuicCloseLinger.UntilPeerDone, is QuicCloseLinger.UntilAcknowledged -> Unit
    }
    when (val trace = options.trace) {
        is Tracing.Off -> Unit
        is Tracing.Captured ->
            when (trace.capture.qlog) {
                is QlogDeclaration.NotBudgeted, is QlogDeclaration.Budgeted -> Unit
            }
    }
    when (options.networkMonitor) {
        is NetworkMonitorSource.ProcessDefault, is NetworkMonitorSource.Supplied -> Unit
    }
    when (options.sessionStore) {
        is QuicSessionStore.NotKept, is QuicSessionStore.InMemory, is QuicSessionStore.Supplied -> Unit
    }
    when (options.handshakePacing) {
        is HandshakePacing.Rfc9002, is HandshakePacing.Adaptive -> Unit
    }
    when (options.handshakePolicy) {
        is HandshakePolicy.Bounded, is HandshakePolicy.UntilClosed -> Unit
    }
    when (options.udpBatching) {
        UdpBatching.Newest, UdpBatching.PublicCallsOnly, UdpBatching.WithoutSegments, UdpBatching.OneDatagramPerCall -> Unit
    }
    when (options.appleTrustSource) {
        is AppleTrustSource.SystemTrustStore, is AppleTrustSource.BundledMozillaRoots -> Unit
    }
    when (options.incomingStreams) {
        is IncomingStreams.ByRole, is IncomingStreams.Refuse, is IncomingStreams.Accept -> Unit
    }
    val datagrams =
        when (val support = options.datagrams) {
            is DatagramSupport.Disabled -> OptionVerdict.Honoured
            is DatagramSupport.Enabled -> datagramVerdict(support.options)
        }
    return firstRefused(payloadVerdict(options.maxUdpPayloadSize), datagrams)
}

/** The smallest UDP payload every QUIC path carries (RFC 9000): a handshake packet does not fit in less. */
internal const val MIN_UDP_PAYLOAD = 1200

/** A payload within [MIN_UDP_PAYLOAD] and the [MAX_DATAGRAM] the core's receive buffers hold; outside it, a refusal. */
private fun payloadVerdict(maxUdpPayloadSize: Int): OptionVerdict =
    when {
        maxUdpPayloadSize < MIN_UDP_PAYLOAD -> refused(QuicRefusal.Option.MaxUdpPayload.TooSmall(maxUdpPayloadSize, MIN_UDP_PAYLOAD))
        maxUdpPayloadSize > MAX_DATAGRAM -> refused(QuicRefusal.Option.MaxUdpPayload.TooLarge(maxUdpPayloadSize, MAX_DATAGRAM))
        else -> OptionVerdict.Honoured
    }

/**
 * The core's own send and receive queues honour every overflow rule, every maximum age that is positive, and every send
 * depth that holds its hand-off, its door and one queued datagram.
 */
private fun datagramVerdict(options: DatagramOptions): OptionVerdict {
    when (options.overflow) {
        is DatagramOverflow.RefuseNew, is DatagramOverflow.EvictOldest -> Unit
    }
    val depth =
        if (options.sendQueueLen >= MIN_SEND_DEPTH) {
            OptionVerdict.Honoured
        } else {
            refused(QuicRefusal.Option.DatagramSendQueue.TooShort(options.sendQueueLen, MIN_SEND_DEPTH))
        }
    return firstRefused(depth, ageVerdict(options.outgoingMaxAge), ageVerdict(options.incomingMaxAge))
}

private fun ageVerdict(age: DatagramMaxAge): OptionVerdict =
    when (age) {
        is DatagramMaxAge.Unbounded -> OptionVerdict.Honoured
        is DatagramMaxAge.Within ->
            if (age.age.isPositive()) OptionVerdict.Honoured else refused(QuicRefusal.Option.DatagramMaxAge.NotPositive(age.age))
    }
