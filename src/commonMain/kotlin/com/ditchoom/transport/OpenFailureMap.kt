@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalOutcomeApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd

// The one place where what an engine says (a TransportFailure, a Throwable, any Failure) becomes the case of an open or of a bind. Engines build a
// NotOpened or a NotBound by calling these; nothing else builds a case from a fault, so a leaf that is added to TransportFailure is a compile error
// here and nowhere else.

/** The case of an open to [dialed] that [why] is. */
@InternalSocketApi
fun NotOpened(
    why: TransportFailure,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Connect -> connectCase(why, dialed)
        is TransportFailure.Listen -> listenCase(why, dialed)
        is TransportFailure.UnknownHost ->
            when (why) {
                is TransportFailure.UnknownHost.NoAddress -> NotOpened.NameNotFound.NoAddress(dialed, why.name)
                is TransportFailure.UnknownHost.ResolveFailed -> NotOpened.NameNotFound.ResolveFailed(dialed, why.name, why.why)
            }
        is TransportFailure.Timeout -> timeoutCase(why, dialed)
        is TransportFailure.Resource ->
            when (why) {
                is TransportFailure.Resource.OutOfMemory -> NotOpened.NothingLeft.OutOfMemory(dialed, why.platform)
                is TransportFailure.Resource.DescriptorsExhausted ->
                    NotOpened.NothingLeft.DescriptorsExhausted(
                        dialed,
                        why.exhaustion,
                        why.platform,
                    )
                is TransportFailure.Resource.NoSocket -> NotOpened.NothingLeft.NoSocket(dialed, why.platform)
            }
        is TransportFailure.Tls -> tlsCase(why, dialed)
        is TransportFailure.Io -> ioCase(why as IoFault, dialed)
        is TransportFailure.Closed -> closedCase(why, dialed)
    }

private fun closedCase(
    why: TransportFailure.Closed,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Closed.NetworkLost -> NotOpened.NoNetwork.NetworkLost(dialed, why.network, why.why)
        is TransportFailure.Closed.LinkLost -> NotOpened.NoNetwork.LinkLost(dialed, why.why, why.platform)
        // A peer that resets while the open is under way turned it away; the TSV left these to End.Lost, the engines say them on an open.
        is TransportFailure.Closed.ConnectionReset -> NotOpened.TurnedAway.Reset(dialed, why.platform)
        is ClosedFault.LoopStopped -> ScopeEnded(ScopeEnd.ShutdownCalled)
        // What no open has a case for, each named so that a leaf added to Closed is a compile error here: the system's words, with the kind they had.
        is TransportFailure.Closed.BrokenPipe,
        TransportFailure.Closed.EndOfStream,
        TransportFailure.Closed.EndUnconfirmed,
        ClosedFault.Closed,
        ClosedFault.WriteFinished,
        is ClosedFault.ClosedDuring,
        ClosedFault.ClosedAfterTransmissionError,
        ClosedFault.NotConnected,
        ClosedFault.WriteCancelledInFlight,
        is ClosedFault.Answered,
        is ClosedFault.Platform,
        -> NotOpened.NotKnown.SystemSaid(dialed, PlatformDetail.Text(why.description), why.kind)
    }

private fun connectCase(
    why: TransportFailure.Connect,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Connect.Refused -> NotOpened.TurnedAway.PortClosed(why.dialed, why.platform)
        is TransportFailure.Connect.NetworkUnreachable -> NotOpened.NoNetwork.NetworkUnreachable(why.dialed, why.platform)
        is TransportFailure.Connect.HostUnreachable -> NotOpened.NoAnswer.HostUnreachable(why.dialed, why.platform)
        is TransportFailure.Connect.ResetWhileConnecting -> NotOpened.TurnedAway.Reset(why.dialed, why.platform)
        is TransportFailure.Connect.LinkLost -> NotOpened.NoNetwork.LinkLost(why.dialed, why.why, why.platform)
        is TransportFailure.Connect.HandshakeClosedByPeer ->
            NotOpened.TurnedAway.HandshakeClosedByPeer(why.dialed, why.code, why.reason, why.platform)
        is TransportFailure.Connect.HandshakeClosedByPeerApplication ->
            NotOpened.TurnedAway.HandshakeClosedByPeerApplication(why.dialed, why.code, why.reason, why.platform)
        is TransportFailure.Connect.AccessDenied -> NotOpened.NotAllowed.SystemForbids(why.dialed, why.access, why.platform)
        is TransportFailure.Connect.OutOfMemory -> NotOpened.NothingLeft.OutOfMemory(why.dialed, why.platform)
        is TransportFailure.Connect.DescriptorsExhausted ->
            NotOpened.NothingLeft.DescriptorsExhausted(
                why.dialed,
                why.exhaustion,
                why.platform,
            )
        is TransportFailure.Connect.OsTimedOut ->
            NotOpened.NoAnswer.Silent(
                why.dialed,
                SilentPhase.Connect,
                Waited.AsLongAsTheSystemDoes,
                LocalStall.Unsupported,
            )
        is TransportFailure.Connect.NoLocalPort -> NotOpened.NothingLeft.NoLocalPort(why.dialed, why.platform)
        is TransportFailure.Connect.NotAllowed -> NotOpened.NotAllowed.DialRefused(why.dialed, why.why)
        is TransportFailure.Connect.NoAllowedNetwork -> NotOpened.NoNetwork.NoAllowedNetwork(why.dialed, why.why)
        is TransportFailure.Connect.Unclassified -> NotOpened.NotKnown.SystemSaid(why.dialed, why.platform, why.kind)
    }

private fun listenCase(
    why: TransportFailure.Listen,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Listen.AddressInUse -> NotOpened.BadSetup.AddressInUse(dialed, why.platform)
        is TransportFailure.Listen.AddressNotLocal -> NotOpened.BadSetup.AddressNotLocal(dialed, why.platform)
        is TransportFailure.Listen.PermissionDenied -> NotOpened.NotAllowed.SystemForbids(dialed, NetworkAccess.SystemPolicy, why.platform)
        is TransportFailure.Listen.NoAllowedNetwork -> NotOpened.NoNetwork.NoAllowedNetwork(dialed, why.why)
        is TransportFailure.Listen.ChoosesNoNetwork -> NotOpened.NotKnown.SystemSaid(dialed, PlatformDetail.Text(why.description), why.kind)
    }

private fun timeoutCase(
    why: TransportFailure.Timeout,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Timeout.Connect ->
            NotOpened.NoAnswer.Silent(
                why.dialed,
                SilentPhase.Connect,
                Waited.Of(why.deadline),
                why.localStall,
            )
        is TransportFailure.Timeout.CheckingAddress ->
            NotOpened.NoAnswer.Silent(why.dialed, SilentPhase.CheckingAddress, Waited.Of(why.deadline), why.localStall)
        is TransportFailure.Timeout.Handshake ->
            NotOpened.NoAnswer.Silent(
                dialed,
                SilentPhase.Handshake,
                Waited.AsLongAsTheSystemDoes,
                why.localStall,
            )
        is TransportFailure.Timeout.Read, is TransportFailure.Timeout.Write ->
            NotOpened.NotKnown.SystemSaid(dialed, PlatformDetail.Text(why.description), why.kind)
    }

private fun tlsCase(
    why: TransportFailure.Tls,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TransportFailure.Tls.NoApplicationProtocol -> NoCommonProtocol(why.offered)
        is TransportFailure.Tls.ServerCertificateRejected -> Untrusted(TrustFailure.Chain(why.rejection))
        is TransportFailure.Tls.CertificateHashPinning -> Untrusted(TrustFailure.Hash(why.failure))
        is TransportFailure.Tls.KeyNotPinned -> Untrusted(TrustFailure.Key(why.onThePath, why.pinned))
        is TransportFailure.Tls.ClientCertificateRejected -> Untrusted(TrustFailure.Chain(why.rejection))
        is TransportFailure.Tls.IdentityUnusable -> NotOpened.BadSetup.TlsSetup(dialed, why)
        is TlsFault -> tlsFaultCase(why, dialed)
    }

private fun tlsFaultCase(
    why: TlsFault,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is TlsFault.RefusedByPeer, is TlsFault.RefusedByPeerAs ->
            // An alert about the certificate the dialing client sent is about OUR certificate.
            if (why.kind is FailureKind.NotSecure) {
                NotOpened.NotSecure.OwnCertificateRefused(
                    dialed,
                    why,
                )
            } else {
                NotOpened.TurnedAway.RefusedByPeer(dialed, why)
            }
        is TlsFault.CertificateInvalid -> Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(why.description)))
        is TlsFault.HandshakeFailed, is TlsFault.IoFailed, is TlsFault.Platform -> NotOpened.NotSecure.HandshakeFailed(dialed, why)
        is TlsFault.HandshakeTimedOut ->
            NotOpened.NoAnswer.Silent(
                dialed,
                SilentPhase.Handshake,
                Waited.Of(why.limit),
                LocalStall.Unsupported,
            )
        is TlsFault.NotATlsVersion, is TlsFault.NotATlsWireVersion -> NotOpened.NotSecure.NotTls(dialed, why)
        // A server that settled on a protocol we did not offer broke the protocol: the fault keeps its kind (peerBroken).
        is TlsFault.ApplicationProtocolNotOffered, TlsFault.ApplicationProtocolUnrecognised ->
            NotOpened.NotSecure.HandshakeFailed(
                dialed,
                why,
            )
        is TlsFault.SetupFailed,
        is TlsFault.TrustStoreNotLoaded,
        is TlsFault.SystemRootsNotListed,
        is TlsFault.IdentityNotMade,
        is TlsFault.CertificateTooLarge,
        is TlsFault.ServerNameNotTaken,
        TlsFault.NotBuiltYet,
        -> NotOpened.BadSetup.TlsSetup(dialed, why)
    }

private fun ioCase(
    why: IoFault,
    dialed: Dialed,
): NotOpened =
    when (why) {
        is IoFault.ConnectCancelled -> ScopeEnded(ScopeEnd.Cancelled)
        is IoFault.SendAllocationFailed -> NotOpened.NothingLeft.OutOfMemory(dialed)
        is IoFault.NoEphemeralPort -> NotOpened.NothingLeft.NoLocalPort(dialed, why.range)
        is IoFault.PortUnavailable -> NotOpened.BadSetup.AddressInUse(dialed, why.platform)
        is IoFault.CallRejected,
        is IoFault.BufferNotAddressable,
        is IoFault.InvalidAddress,
        is IoFault.ConnectionNotCreated,
        is IoFault.NoSockets,
        is IoFault.ListenerNotConfigured,
        -> NotOpened.BadSetup.CallRejected(dialed, why)
        is IoFault.Unmapped, is IoFault.StreamFailed ->
            NotOpened.NotKnown.SystemSaid(
                dialed,
                PlatformDetail.Text(why.description),
                why.kind,
            )
    }

/** The case of a datagram open to [dialed] that [why] is; one that no datagram open can have is an engine's defect, told as [notOpenedOf] says. */
@InternalSocketApi
fun UdpNotOpened(
    why: TransportFailure,
    dialed: Dialed,
): UdpNotOpened = udpNotOpenedOf(why, dialed)

/** The case of a bind at [at] that [why] is. */
@InternalSocketApi
fun NotBound(
    at: BindTo,
    why: TransportFailure,
): NotBound =
    when (why) {
        is TransportFailure.Listen ->
            when (why) {
                is TransportFailure.Listen.AddressInUse -> NotBound.PortTaken.AddressInUse(at, why.port, why.platform)
                is TransportFailure.Listen.AddressNotLocal -> NotBound.NoSuchAddress.AddressNotLocal(at, why.platform)
                is TransportFailure.Listen.PermissionDenied -> NotBound.NotAllowed.SystemForbids(at, why.port, why.platform)
                is TransportFailure.Listen.NoAllowedNetwork -> NotBound.NoSuchAddress.NoAllowedNetwork(at, why.networks, why.why)
                is TransportFailure.Listen.ChoosesNoNetwork -> NotBound.BadSetup.ChoosesNoNetwork(at, why.networks)
            }
        is TransportFailure.UnknownHost ->
            when (why) {
                is TransportFailure.UnknownHost.NoAddress -> NotBound.NoSuchAddress.NoAddress(at, why.name)
                is TransportFailure.UnknownHost.ResolveFailed -> NotBound.NoSuchAddress.ResolveFailed(at, why.name, why.why)
            }
        is TransportFailure.Resource ->
            when (why) {
                is TransportFailure.Resource.OutOfMemory -> NotBound.NothingLeft.OutOfMemory(at, why.platform)
                is TransportFailure.Resource.DescriptorsExhausted ->
                    NotBound.NothingLeft.DescriptorsExhausted(
                        at,
                        why.exhaustion,
                        why.platform,
                    )
                is TransportFailure.Resource.NoSocket -> NotBound.NothingLeft.NoSocket(at, why.platform)
            }
        is TransportFailure.Connect -> notBoundSaid(at, why)
        is TransportFailure.Timeout -> notBoundSaid(at, why)
        is TransportFailure.Closed ->
            when (why) {
                is ClosedFault.LoopStopped -> ScopeEnded(ScopeEnd.ShutdownCalled)
                is TransportFailure.Closed.NetworkLost,
                is TransportFailure.Closed.LinkLost,
                is TransportFailure.Closed.ConnectionReset,
                is TransportFailure.Closed.BrokenPipe,
                TransportFailure.Closed.EndOfStream,
                TransportFailure.Closed.EndUnconfirmed,
                ClosedFault.Closed,
                ClosedFault.WriteFinished,
                is ClosedFault.ClosedDuring,
                ClosedFault.ClosedAfterTransmissionError,
                ClosedFault.NotConnected,
                ClosedFault.WriteCancelledInFlight,
                is ClosedFault.Answered,
                is ClosedFault.Platform,
                -> notBoundSaid(at, why)
            }
        is TransportFailure.Tls ->
            when (why) {
                is TransportFailure.Tls.IdentityUnusable,
                is TlsFault.SetupFailed,
                is TlsFault.TrustStoreNotLoaded,
                is TlsFault.SystemRootsNotListed,
                is TlsFault.IdentityNotMade,
                is TlsFault.CertificateTooLarge,
                is TlsFault.ServerNameNotTaken,
                TlsFault.NotBuiltYet,
                -> NotBound.BadSetup.TlsSetup(at, why)
                is TransportFailure.Tls.NoApplicationProtocol,
                is TransportFailure.Tls.ServerCertificateRejected,
                is TransportFailure.Tls.CertificateHashPinning,
                is TransportFailure.Tls.KeyNotPinned,
                is TransportFailure.Tls.ClientCertificateRejected,
                is TlsFault.RefusedByPeer,
                is TlsFault.RefusedByPeerAs,
                is TlsFault.CertificateInvalid,
                is TlsFault.HandshakeFailed,
                is TlsFault.IoFailed,
                is TlsFault.Platform,
                is TlsFault.HandshakeTimedOut,
                is TlsFault.NotATlsVersion,
                is TlsFault.NotATlsWireVersion,
                is TlsFault.ApplicationProtocolNotOffered,
                TlsFault.ApplicationProtocolUnrecognised,
                -> notBoundSaid(at, why)
            }
        is TransportFailure.Io ->
            when (val fault = why as IoFault) {
                is IoFault.ConnectCancelled -> ScopeEnded(ScopeEnd.Cancelled)
                is IoFault.SendAllocationFailed -> NotBound.NothingLeft.OutOfMemory(at)
                is IoFault.NoEphemeralPort -> NotBound.NothingLeft.NoLocalPort(at, fault.range)
                is IoFault.PortUnavailable -> NotBound.PortTaken.AddressInUse(at, at.port, fault.platform)
                is IoFault.CallRejected,
                is IoFault.BufferNotAddressable,
                is IoFault.InvalidAddress,
                is IoFault.ConnectionNotCreated,
                is IoFault.NoSockets,
                is IoFault.ListenerNotConfigured,
                -> NotBound.BadSetup.CallRejected(at, fault)
                is IoFault.Unmapped, is IoFault.StreamFailed -> notBoundSaid(at, why)
            }
    }

private fun notBoundSaid(
    at: BindTo,
    why: TransportFailure,
): NotBound = NotBound.NotKnown.SystemSaid(at, PlatformDetail.Text(why.description), why.kind)

/**
 * The case of an open to [dialed] that [failure] is, whatever an engine, a layer or an interceptor answered: a [NotOpened] is itself, a
 * [TransportFailure] is its case, code that threw is [OwnCodeThrew]. Anything else is not something an open can say. It is an engine's defect: it
 * is told to [UnnamedFailures] (which the test kits make a failure of the test) and the open answers [NotOpened.NotKnown.SystemSaid], so that
 * nothing is lost and no app is given an exception.
 */
@InternalSocketApi
fun notOpenedOf(
    failure: Failure,
    dialed: Dialed,
): NotOpened =
    when (failure) {
        is NotOpened -> failure
        is TransportFailure -> NotOpened(failure, dialed)
        is End.Threw -> OwnCodeThrew(failure.cause)
        else -> {
            UnnamedFailures.told("open", failure)
            NotOpened.NotKnown.SystemSaid(dialed, PlatformDetail.Text(failure.toString()), failure.kind)
        }
    }

/** [notOpenedOf] for a datagram open: the groups that need a peer to answer are not what a datagram socket can have, so such a case is an engine's defect too. */
@InternalSocketApi
fun udpNotOpenedOf(
    failure: Failure,
    dialed: Dialed,
): UdpNotOpened =
    when (val case = notOpenedOf(failure, dialed)) {
        is UdpNotOpened -> case
        else -> {
            UnnamedFailures.told("open of a datagram socket", case)
            NotOpened.NotKnown.SystemSaid(dialed, PlatformDetail.Text(case.toString()), case.kind)
        }
    }

/** The case of a bind at [at] that [failure] is, as [notOpenedOf] says for an open. */
@InternalSocketApi
fun notBoundOf(
    failure: Failure,
    at: BindTo,
): NotBound =
    when (failure) {
        is NotBound -> failure
        is TransportFailure -> NotBound(at, failure)
        is End.Threw -> OwnCodeThrew(failure.cause)
        else -> {
            UnnamedFailures.told("bind", failure)
            NotBound.NotKnown.SystemSaid(at, PlatformDetail.Text(failure.toString()), failure.kind)
        }
    }
