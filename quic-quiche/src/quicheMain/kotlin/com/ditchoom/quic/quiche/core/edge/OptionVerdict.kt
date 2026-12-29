package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.DatagramMaxAge
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramOverflow
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicCloseLinger
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.RootsHere
import com.ditchoom.quic.quiche.core.conn.MIN_SEND_DEPTH
import com.ditchoom.quic.quiche.resolveVerifyPeer
import com.ditchoom.quic.quiche.rootsHere
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.network.StandbyGrant
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.network.grants
import com.ditchoom.transport.network.standbySourceOfThisDevice
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.HostnameCheck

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
    standby: StandbySource = standbySourceOfThisDevice,
    radios: RadioSource = radioSourceOfThisRuntime,
): OptionVerdict =
    firstRefused(
        migrationVerdict(options.migration, radios),
        standbyVerdict(options.standbyLink, options.migration, standby),
        earlyDataVerdict(options.resumption, options.applicationProtocols),
        trustVerdict(options),
        transportVerdict(options),
    )

/** [verdictOn] for a serve: the authorities of its clients are in [tls], never in the options. */
internal fun serverVerdictOn(
    options: QuicOptions,
    tls: QuicTlsConfig,
): OptionVerdict {
    if (options.clientIdentity is QuicClientIdentity.Presents) return refused(QuicRefusal.Option.ClientAuth.ClientIdentityOnServer)
    val placed = if (options.trust == ClientTrust.System) OptionVerdict.Honoured else refused(QuicRefusal.Option.Trust.SetOnAServer)
    return firstRefused(placed, clientAuthVerdict(tls, options), verdictOn(options, radios = RadioSource.None))
}

/** Required authentication always checks a new certificate against this listener's own anchors. */
internal fun clientAuthVerdict(
    tls: QuicTlsConfig,
    options: QuicOptions,
): OptionVerdict {
    val trust =
        when (val auth = tls.clientAuth) {
            ClientAuth.None -> return OptionVerdict.Honoured
            is ClientAuth.Optional -> auth.trust
            is ClientAuth.Required -> {
                if (options.earlyData == ServerEarlyData.Accepted || tls.sessionTicketKeys is QuicSessionTicketKeys.Shared) {
                    return refused(QuicRefusal.Option.ClientAuth.FreshHandshakeRequired)
                }
                auth.trust
            }
        }
    return when (trust) {
        is ClientTrust.System -> refused(QuicRefusal.Option.ClientAuth.SystemTrustNotUsed)
        is ClientTrust.Anchors -> anchorsVerdict(QuicOptions.Default.withTrust(trust))
    }
}

/** The chain and the name are checked together, against roots there are; a source of roots this platform has not is refused. */
private fun trustVerdict(options: QuicOptions): OptionVerdict {
    val name =
        when (val check = options.certificateCheck) {
            CertificateCheck.Skipped -> OptionVerdict.Honoured
            is CertificateCheck.Required ->
                when (check.hostname) {
                    HostnameCheck.Required -> OptionVerdict.Honoured
                    HostnameCheck.Skipped -> refused(QuicRefusal.Option.Trust.NameAlwaysChecked)
                }
        }
    val source =
        when (options.appleTrustSource) {
            is AppleTrustSource.SystemTrustStore -> OptionVerdict.Honoured
            is AppleTrustSource.BundledMozillaRoots ->
                if (rootsHere == RootsHere.SystemOrBundled && options.trust == ClientTrust.System && !options.pinsAlone()) {
                    OptionVerdict.Honoured
                } else {
                    refused(QuicRefusal.Option.Trust.BundledRootsNotUsed)
                }
        }
    return firstRefused(name, anchorsVerdict(options), source)
}

/** Whether a pinned hash is all that is checked, so that no root is asked for. */
private fun QuicOptions.pinsAlone(): Boolean = serverCertificateHashes.isNotEmpty() && !resolveVerifyPeer(this)

/** Anchors with no certificate among them would leave the system's roots in their place, and beside a pinned hash alone nothing reads them. */
private fun anchorsVerdict(options: QuicOptions): OptionVerdict =
    when (options.trust) {
        is ClientTrust.System -> OptionVerdict.Honoured
        is ClientTrust.Anchors ->
            when {
                options.trustedCaCertificatesPem.isEmpty() -> refused(QuicRefusal.Option.Trust.NoCertificate)
                resolveVerifyPeer(options) -> OptionVerdict.Honoured
                else -> refused(QuicRefusal.Option.Trust.AnchorsNotUsed)
            }
    }

/**
 * [verdictOn] for a client connect: a handshake it starts offers at least one application protocol (the connect sets it from its
 * `Alpn`; an engine called with options that never went through one is refused here).
 */
internal fun clientVerdictOn(
    options: QuicOptions,
    standby: StandbySource = standbySourceOfThisDevice,
    radios: RadioSource = radioSourceOfThisRuntime,
): OptionVerdict =
    firstRefused(
        protocolVerdict(options.applicationProtocols),
        verdictOn(options, standby, radios),
        identityVerdict(options),
    )

/** A check made after the handshake would disclose the client's certificate before it could reject the server. */
private fun identityVerdict(options: QuicOptions): OptionVerdict {
    if (options.clientIdentity is QuicClientIdentity.None) return OptionVerdict.Honoured
    if (options.resumption !is QuicResumption.None) return refused(QuicRefusal.Option.ClientAuth.FreshHandshakeRequired)
    if (!resolveVerifyPeer(options) || options.checksServerAfterHandshake()) {
        return refused(QuicRefusal.Option.ClientAuth.ServerVerificationRequired)
    }
    return OptionVerdict.Honoured
}

/** A handshake offers at least one application protocol. */
private fun protocolVerdict(applicationProtocols: List<ApplicationProtocol>): OptionVerdict =
    if (applicationProtocols.isEmpty()) refused(QuicRefusal.Option.NoApplicationProtocol) else OptionVerdict.Honoured

private fun firstRefused(vararg verdicts: OptionVerdict): OptionVerdict =
    verdicts.firstOrNull { it !is OptionVerdict.Honoured } ?: OptionVerdict.Honoured

private fun refused(refusal: QuicRefusal) = OptionVerdict.Refused(refusal)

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
        is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> OptionVerdict.Honoured
        is StandbyLink.KeepCellularReady ->
            when (migration) {
                is MigrationPolicy.Forbidden, is MigrationPolicy.Manual, is MigrationPolicy.Pinned ->
                    refused(
                        QuicRefusal.Platform.StandbyLinkNotHeld,
                    )
                is MigrationPolicy.Automatic ->
                    if (standby.grants(link) == StandbyGrant.Granted) {
                        OptionVerdict.Honoured
                    } else {
                        refused(QuicRefusal.Platform.StandbyLinkNotHeld)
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
        is QuicCloseLinger.Immediate, is QuicCloseLinger.UntilPeerDone, is QuicCloseLinger.UntilAcked -> Unit
    }
    when (val trace = options.trace) {
        is Tracing.Off -> Unit
        is Tracing.Captured ->
            when (trace.capture.qlog) {
                is QlogDeclaration.NotBudgeted, is QlogDeclaration.Budgeted -> Unit
            }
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
    when (options.incomingStreams) {
        is IncomingStreams.ByRole, is IncomingStreams.Refuse, is IncomingStreams.Accept -> Unit
    }
    val datagrams =
        when (val support = options.datagrams) {
            is DatagramSupport.Disabled -> OptionVerdict.Honoured
            is DatagramSupport.Enabled -> datagramVerdict(support.options)
        }
    return firstRefused(payloadVerdict(options.maxUdpPayloadSize), keepAliveVerdict(options.keepAlive, options.idleTimeout), datagrams)
}

/** A keepalive that pings sooner than a bounded idle timeout ends the connection; one that cannot beat it is refused. */
private fun keepAliveVerdict(
    keepAlive: KeepAlivePolicy,
    idleTimeout: IdleTimeout,
): OptionVerdict =
    when (keepAlive) {
        is KeepAlivePolicy.Off -> OptionVerdict.Honoured
        is KeepAlivePolicy.Every ->
            when (idleTimeout) {
                is IdleTimeout.Never -> OptionVerdict.Honoured
                is IdleTimeout.After ->
                    if (keepAlive.interval < idleTimeout.duration) {
                        OptionVerdict.Honoured
                    } else {
                        refused(QuicRefusal.Option.KeepAlive.NotBelowIdleTimeout(keepAlive.interval, idleTimeout.duration))
                    }
            }
    }

/** The smallest UDP payload every QUIC path carries (RFC 9000): a handshake packet does not fit in less. */
internal const val MIN_UDP_PAYLOAD = 1200

/** A payload within [MIN_UDP_PAYLOAD] and the [MAX_DATAGRAM] the core's receive buffers hold; outside it, a refusal. */
private fun payloadVerdict(maxUdpPayloadSize: ByteCount): OptionVerdict =
    when {
        maxUdpPayloadSize < MIN_UDP_PAYLOAD.bytes ->
            refused(
                QuicRefusal.Option.MaxUdpPayload.TooSmall(maxUdpPayloadSize, MIN_UDP_PAYLOAD.bytes),
            )
        maxUdpPayloadSize > MAX_DATAGRAM.bytes -> refused(QuicRefusal.Option.MaxUdpPayload.TooLarge(maxUdpPayloadSize, MAX_DATAGRAM.bytes))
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
