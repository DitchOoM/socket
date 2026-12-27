package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseNotice
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEndedAfter
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeProgress
import com.ditchoom.quic.QuicHandshakeReached
import com.ditchoom.quic.QuicRttSample
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.HandshakeProgress
import com.ditchoom.quic.quiche.core.life.HandshakeReached
import com.ditchoom.quic.quiche.core.life.PeerKnown
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.refusesOurCertificate

/** The public mirror of what a timed-out handshake had reached. */
internal fun publicProgressOf(progress: HandshakeProgress): QuicHandshakeProgress =
    QuicHandshakeProgress(
        waited = progress.waited,
        firstSample =
            when (val sample = progress.firstSample) {
                is RttSample.None -> QuicRttSample.None
                is RttSample.Sampled -> QuicRttSample.Sampled(sample.rtt)
            },
        prior = progress.prior,
        link = progress.link,
        probes = progress.probes,
        reached =
            when (progress.reached) {
                HandshakeReached.NothingReceived -> QuicHandshakeReached.NothingReceived
                HandshakeReached.PeerAnswered -> QuicHandshakeReached.PeerAnswered
            },
    )

/** The public mirror of how a connection's socket failed. */
internal fun publicFaultOf(fault: SocketFault): QuicSocketFault =
    when (fault) {
        is SocketFault.Closed -> QuicSocketFault.Closed
        is SocketFault.Unnamed -> QuicSocketFault.Unnamed(fault.thrown.throwable)
        is SocketFault.ReopenRefused -> QuicSocketFault.ReopenRefused(fault.thrown.throwable)
        is SocketFault.MoveRefused -> QuicSocketFault.MoveRefused(fault.thrown.throwable)
    }

/** The public mirror of why the network refused a datagram. */
internal fun publicRefusalOf(refusal: SendRefusal): QuicSendRefusal =
    when (refusal) {
        is SendRefusal.TooLarge -> QuicSendRefusal.MessageTooLarge
        is SendRefusal.NetworkUnreachable -> QuicSendRefusal.NetworkUnreachable
        is SendRefusal.HostUnreachable -> QuicSendRefusal.HostUnreachable
        is SendRefusal.PortUnreachable -> QuicSendRefusal.PortUnreachable
        is SendRefusal.NoBufferSpace -> QuicSendRefusal.NoBufferSpace
        is SendRefusal.PermissionDenied -> QuicSendRefusal.PermissionDenied
        is SendRefusal.Unnamed -> QuicSendRefusal.Unnamed(refusal.thrown.throwable)
    }

/** The one mapping from how a connection ended to what callers are told: each [ConnEnd] to its [QuicConnectionEnd]. */
internal fun publicEndOf(end: ConnEnd): QuicConnectionEnd =
    when (end) {
        is ConnEnd.ByPeerTransport -> publicEndOf(end)
        is ConnEnd.ByPeerApplication -> QuicConnectionEnd.Closed.ByPeer.App(end.code, end.reason)
        is ConnEnd.ByLocal -> QuicConnectionEnd.Closed.ByUs.App(end.error)
        is ConnEnd.IdleTimeout -> QuicConnectionEnd.TimedOut.Idle(end.localStall)
        is ConnEnd.HandshakeTimedOut -> QuicConnectionEnd.TimedOut.Handshake(publicProgressOf(end.progress))
        is ConnEnd.NeverSent -> QuicConnectionEnd.TimedOut.NeverSent(end.waited, end.held)
        is ConnEnd.HandshakeSendRefused ->
            QuicConnectionEnd.Refused.BySystem.NothingSent(publicProgressOf(end.progress), publicRefusalOf(end.refusal))
        is ConnEnd.AccessDenied -> QuicConnectionEnd.Refused.BySystem.NoPermission(end.denial)
        is ConnEnd.SocketFailed -> QuicConnectionEnd.Network.SocketFailed(publicFaultOf(end.fault))
        is ConnEnd.ProcessingFailed -> QuicConnectionEnd.Crashed(end.thrown.throwable)
        is ConnEnd.CallerFailed -> QuicConnectionEnd.Crashed(end.thrown.throwable)
        is ConnEnd.LoopFailed -> end.loop.publicEnd()
        is ConnEnd.LoopStopped -> QuicConnectionEnd.Closed.ByUs.LoopStopped
        is ConnEnd.ServerClosed -> QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.Sent)
        is ConnEnd.ServerClosedUnsettled -> QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.NotSent)
        is ConnEnd.NoErrorRecorded -> QuicConnectionEnd.Network.Unexplained
        is ConnEnd.Released -> QuicConnectionEnd.Closed.ByUs.Released
        is ConnEnd.NetworkLost -> QuicConnectionEnd.Network.Gone.NoNetwork
        is ConnEnd.LocalAddressGone -> QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.IdleTime)
        is ConnEnd.NoWayBack -> QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.NoWayBack)
        is ConnEnd.NoUsablePath -> QuicConnectionEnd.Network.Gone.NoPathLeft
        is ConnEnd.EarlyDataRejected -> QuicConnectionEnd.Refused.EarlyData(end.reason, end.change)
        is ConnEnd.ServerCertificateRefused -> QuicConnectionEnd.Refused.Certificate.Theirs(end.refusal)
    }

/** Where [end] was thrown, where it is a crash. */
internal fun crashSiteOf(end: ConnEnd): CrashSite =
    when (end) {
        is ConnEnd.ProcessingFailed -> CrashSite.Processing
        is ConnEnd.CallerFailed -> CrashSite.Caller
        is ConnEnd.LoopFailed ->
            when (end.loop) {
                is LoopEnd.PassFailed -> CrashSite.Loop
                is LoopEnd.ThreadRefused -> CrashSite.None
            }
        is ConnEnd.ByPeerTransport, is ConnEnd.ByPeerApplication, is ConnEnd.ByLocal, is ConnEnd.IdleTimeout, is ConnEnd.HandshakeTimedOut,
        is ConnEnd.HandshakeSendRefused, is ConnEnd.AccessDenied, is ConnEnd.NeverSent, is ConnEnd.Released,
        is ConnEnd.SocketFailed, is ConnEnd.LoopStopped, is ConnEnd.ServerClosed, is ConnEnd.NoErrorRecorded,
        is ConnEnd.NetworkLost, is ConnEnd.LocalAddressGone, is ConnEnd.NoWayBack, is ConnEnd.ServerClosedUnsettled,
        is ConnEnd.NoUsablePath, is ConnEnd.EarlyDataRejected, is ConnEnd.ServerCertificateRefused,
        -> CrashSite.None
    }

/** A close by the server we checked that refuses our certificate is that refusal; any other is the peer's close as it came. */
private fun publicEndOf(end: ConnEnd.ByPeerTransport): QuicConnectionEnd {
    val error = end.error
    if (end.known == PeerKnown.ServerChecked && error is QuicError.CryptoError) {
        val alert = TlsAlert(error.tlsAlert)
        if (alert.refusesOurCertificate) {
            return QuicConnectionEnd.Refused.Certificate.Ours(alert, end.reason)
        }
    }
    return QuicConnectionEnd.Closed.ByPeer.Protocol(error, end.frame, end.reason)
}

/** The exception that reports [end] to a caller who was [during] something, for channels that are closed with one. */
internal fun endedWith(
    end: ConnEnd,
    during: QuicCloseCircumstance,
): Throwable = closeOf(end, during)

/** The circumstance a close names: the failure that ended the connection, else what its caller was [during]. */
internal fun ConnEnd.circumstance(during: QuicCloseCircumstance): QuicCloseCircumstance =
    when (this) {
        is ConnEnd.ProcessingFailed -> QuicCloseCircumstance.ProcessingFailed
        is ConnEnd.LoopFailed -> QuicCloseCircumstance.LoopThreadFailed
        is ConnEnd.CallerFailed -> QuicCloseCircumstance.CallerThreadFailed
        is ConnEnd.Released -> QuicCloseCircumstance.Released
        is ConnEnd.ByPeerTransport, is ConnEnd.ByPeerApplication, is ConnEnd.ByLocal, is ConnEnd.IdleTimeout, is ConnEnd.HandshakeTimedOut,
        is ConnEnd.HandshakeSendRefused, is ConnEnd.AccessDenied, is ConnEnd.NeverSent,
        is ConnEnd.SocketFailed, is ConnEnd.LoopStopped, is ConnEnd.ServerClosed, is ConnEnd.NoErrorRecorded,
        is ConnEnd.NetworkLost, is ConnEnd.LocalAddressGone, is ConnEnd.NoWayBack, is ConnEnd.ServerClosedUnsettled,
        is ConnEnd.NoUsablePath, is ConnEnd.EarlyDataRejected, is ConnEnd.ServerCertificateRefused,
        -> during
    }
