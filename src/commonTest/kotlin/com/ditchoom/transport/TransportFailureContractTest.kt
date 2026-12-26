@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.testkit.contract.FailureTreeContract
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The shared failure-tree contract over every leaf of [TransportFailure], plus what each family's facts promise. */
class TransportFailureContractTest : FailureTreeContract() {
    override val leaves: List<FailureFacts> = allLeaves()

    override fun isOpenPhase(leaf: FailureFacts): Boolean {
        val failure = leaf as TransportFailure
        return when (failure) {
            is TransportFailure.Connect,
            is TransportFailure.Listen,
            is TransportFailure.UnknownHost,
            is TransportFailure.Timeout.Connect,
            is TransportFailure.Timeout.CheckingAddress,
            is TransportFailure.Timeout.Handshake,
            is TransportFailure.Tls.NoApplicationProtocol,
            is TransportFailure.Tls.CertificateHashPinning,
            is TransportFailure.Tls.ServerCertificateRejected,
            is TransportFailure.Tls.ClientCertificateRejected,
            is TransportFailure.Tls.IdentityUnusable,
            ClosedFault.NotConnected,
            is IoFault.ConnectCancelled,
            is IoFault.NoEphemeralPort,
            is IoFault.PortUnavailable,
            is IoFault.InvalidAddress,
            IoFault.ConnectionNotCreated,
            IoFault.ListenerNotConfigured,
            is TlsFault.HandshakeFailed,
            is TlsFault.CertificateInvalid,
            is TlsFault.HandshakeTimedOut,
            is TlsFault.SetupFailed,
            is TlsFault.TrustStoreNotLoaded,
            is TlsFault.ApplicationProtocolNotOffered,
            TlsFault.ApplicationProtocolUnrecognised,
            is TlsFault.NotATlsVersion,
            is TlsFault.NotATlsWireVersion,
            is TlsFault.CertificateTooLarge,
            is TlsFault.ServerNameNotTaken,
            -> true
            // An alert of the peer in the handshake leaves no connection; on an open one it ends it.
            is TlsFault.RefusedByPeer -> failure.phase == TlsIoPhase.Handshake
            is TlsFault.RefusedByPeerAs -> failure.phase == TlsIoPhase.Handshake
            is IoFault.Unmapped -> failure.site.isOpenPhase()
            is IoFault.CallRejected -> failure.operation.isOpenPhase()
            else -> false
        }
    }

    override fun exceptionOf(leaf: FailureFacts): Throwable = TransportException(leaf as TransportFailure)

    override fun messageOf(leaf: FailureFacts): String = (leaf as TransportFailure).description

    @Test
    fun aResetThatRacesTheConnectNeverOpenedAndIsThePeers() {
        val leaf = TransportFailure.Connect.ResetWhileConnecting(DIALED)
        assertEquals(FailureFacts.State.NeverOpened, leaf.state)
        assertEquals(FailureFacts.Cause.Peer, leaf.cause)
        assertEquals(FailureFacts.Retry.Transient, leaf.retry)
    }

    @Test
    fun aResetOfAnOpenConnectionEndedAndMayHaveBeenDelivered() {
        val state = assertIs<FailureFacts.State.Ended>(TransportFailure.Closed.ConnectionReset().state)
        assertEquals(Delivery.Undelivered.SentNoAck, state.delivery)
    }

    private fun notAllowed(why: DialRefusal) = TransportFailure.Connect.NotAllowed(ENDPOINT, why)

    @Test
    fun anAddressTheCheckRefusedIsRefusedAgainAndOneTheNetworkSaidNothingOfIsNot() {
        for (why in listOf(
            DialRefusal.NotPublic(IpKind.Private),
            DialRefusal.CloudInternal,
            DialRefusal.Stated("no"),
            DialRefusal.CheckThrew(IllegalStateException()),
        )) {
            assertEquals<FailureFacts.Cause>(FailureFacts.Cause.Local, notAllowed(why).cause, "$why")
            assertEquals<FailureFacts.Retry>(FailureFacts.Retry.NotAsIs, notAllowed(why).retry, "$why")
        }
        val unheard = notAllowed(DialRefusal.TranslationUnknown(ResolveFailure.TimedOut))
        assertEquals<FailureFacts.Cause>(FailureFacts.Cause.Network, unheard.cause)
        assertEquals<FailureFacts.Retry>(FailureFacts.Retry.OnNetworkChange, unheard.retry)
    }

    /** A session's plan dials on at its usual pace, 30 seconds at the most, after a refusal the network caused, and more and more slowly after the check's own. */
    @OptIn(ExperimentalSansIoApi::class)
    @Test
    fun aSessionDialsOnAtItsUsualPaceWhenTheNetworkSaidNothingOfTheAddress() {
        fun longest(why: DialRefusal): Duration =
            Reconnect.Exponential
                .decide(Unreachable(notAllowed(why), ENDPOINT), 20, Nanos(0))
                .fold({ error("gave up") }, { it.raw.nanoseconds })
        assertTrue(longest(DialRefusal.TranslationUnknown(ResolveFailure.TimedOut)) in 15.seconds..30.seconds)
        assertTrue(longest(DialRefusal.CloudInternal) in 5.minutes..10.minutes)
    }

    @Test
    fun aNameThatWasNeverAskedForIsWorthAnotherTryAndTheRestWaitsForTheNetwork() {
        fun retry(why: ResolveFailure) = TransportFailure.UnknownHost.ResolveFailed(NAME, why).retry
        assertEquals(FailureFacts.Retry.Transient, retry(ResolveFailure.NotAsked))
        for (why in listOf(ResolveFailure.Unexplained, ResolveFailure.NoNetwork, ResolveFailure.TimedOut, ResolveFailure.Os(1))) {
            assertEquals(FailureFacts.Retry.OnNetworkChange, retry(why), "$why")
        }
    }

    @Test
    fun aLostLinkWaitsForTheNetworkOrABackoff() {
        assertEquals(FailureFacts.Retry.OnNetworkChange, TransportFailure.Closed.LinkLost(LossKind.NetworkGone).retry)
    }

    @Test
    fun aLostLinkOfEveryKindEndedWithItsCauseDerivedFromTheKind() {
        listOf(LossKind.PeerUnanswered, LossKind.DestroyedByOs).forEach { kind ->
            val leaf = TransportFailure.Closed.LinkLost(kind)
            val cause = if (kind == LossKind.DestroyedByOs) FailureFacts.Cause.Local else FailureFacts.Cause.Network
            assertEquals(cause, leaf.cause)
            assertEquals(cause, TransportFailure.Connect.LinkLost(DIALED, kind).cause)
            assertEquals(FailureFacts.Retry.OnNetworkChange, leaf.retry)
            assertEquals(Delivery.Undelivered.SentNoAck, assertIs<FailureFacts.State.Ended>(leaf.state).delivery)
        }
        assertEquals("PeerUnanswered", LossKind.PeerUnanswered.toString())
        assertEquals("DestroyedByOs", LossKind.DestroyedByOs.toString())
        assertTrue(LossKind.PeerUnanswered != LossKind.DestroyedByOs)
    }

    @Test
    fun aLostLinkIsEqualByItsKindAndKeepsThePlatformsWords() {
        assertEquals(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered), TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered))
        val leaf = TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.Text("errno=110"))
        assertTrue("errno=110" in leaf.description, leaf.description)
    }

    @Test
    fun aConnectLinkLostIsThisDevicesWhenTheSystemDestroyedItAndIsRetriedWhenTheNetworkChanges() {
        val leaf = TransportFailure.Connect.LinkLost(DIALED, LossKind.DestroyedByOs, PlatformDetail.Text("errno=103"))
        assertEquals(FailureFacts.State.NeverOpened, leaf.state)
        assertEquals(FailureFacts.Cause.Local, leaf.cause)
        assertEquals(FailureFacts.Cause.Network, TransportFailure.Connect.LinkLost(DIALED, LossKind.PeerUnanswered).cause)
        assertEquals(FailureFacts.Retry.OnNetworkChange, leaf.retry)
        assertEquals(leaf, TransportFailure.Connect.LinkLost(DIALED, LossKind.DestroyedByOs, PlatformDetail.Text("errno=103")))
        assertTrue("errno=103" in leaf.description, leaf.description)
    }

    @Test
    fun everyWithheldAccessIsOursAndNeverRetriedAsItIs() {
        NetworkAccess.entries.forEach { access ->
            val leaf = TransportFailure.Connect.AccessDenied(DIALED, access)
            assertEquals(FailureFacts.Cause.Local, leaf.cause, "$access")
            assertEquals(FailureFacts.State.NeverOpened, leaf.state, "$access")
            assertEquals(FailureFacts.Retry.NotAsIs, leaf.retry, "$access")
        }
    }

    @Test
    fun theTwoPolicyAccessesSayWhatRefuses() {
        val said = listOf(NetworkAccess.SystemPolicy, NetworkAccess.RoutePolicy).map { it.description }
        assertEquals(said.size, said.toSet().size)
        assertTrue(said.all { it.isNotBlank() })
    }

    @Test
    fun anUntrustedCertificateIsNeverRetriedAsItIs() {
        assertEquals(FailureFacts.Cause.Trust, TlsFault.CertificateInvalid(PlatformDetail.None).cause)
        assertEquals(FailureFacts.Retry.NotAsIs, TlsFault.CertificateInvalid(PlatformDetail.None).retry)
    }

    @Test
    fun theNewLeavesCarryTheFactsTheErrorMapNames() {
        fun facts(
            leaf: TransportFailure,
            state: FailureFacts.State,
            cause: FailureFacts.Cause,
            retry: FailureFacts.Retry,
        ) {
            assertEquals(state, leaf.state, "$leaf")
            assertEquals(cause, leaf.cause, "$leaf")
            assertEquals(retry, leaf.retry, "$leaf")
        }
        val never = FailureFacts.State.NeverOpened
        val at80 = LocalPort.At(Port(80))
        facts(TransportFailure.Connect.OsTimedOut(DIALED), never, FailureFacts.Cause.Network, FailureFacts.Retry.Transient)
        facts(TransportFailure.Connect.NoLocalPort(DIALED), never, FailureFacts.Cause.Local, FailureFacts.Retry.Transient)
        facts(TransportFailure.Listen.AddressInUse(at80), never, FailureFacts.Cause.Local, FailureFacts.Retry.Transient)
        facts(TransportFailure.Listen.AddressNotLocal(), never, FailureFacts.Cause.Local, FailureFacts.Retry.OnNetworkChange)
        facts(TransportFailure.Listen.PermissionDenied(at80), never, FailureFacts.Cause.Local, FailureFacts.Retry.NotAsIs)
        SocketOperation.entries.forEach { site ->
            val unmapped = IoFault.Unmapped(site, PlatformCode.Errno(1))
            assertEquals(FailureFacts.Cause.Unknown, unmapped.cause, "$site")
            assertEquals(FailureFacts.Retry.NotAsIs, unmapped.retry, "$site")
            val rejected = IoFault.CallRejected(site, PlatformCode.Errno(1))
            assertEquals(FailureFacts.Cause.Defect, rejected.cause, "$site")
            assertEquals(FailureFacts.Retry.NotAsIs, rejected.retry, "$site")
            assertEquals(unmapped.state, rejected.state, "$site")
        }
        assertEquals(FailureFacts.State.NeverOpened, IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Errno(1)).state)
        assertEquals(
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)),
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)),
        )
        assertTrue(
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)) != IoFault.Unmapped(SocketOperation.Write, PlatformCode.Errno(5)),
        )
    }

    @Test
    fun theExceptionDerivesItsMessageFromTheFailure() {
        assertEquals("Connection refused by peer: $DIALED", TransportException(TransportFailure.Connect.Refused(DIALED)).message)
    }
}

/** The calls that happen before a connection or a listener exists. */
private fun SocketOperation.isOpenPhase(): Boolean =
    this == SocketOperation.Connect || this == SocketOperation.Listen || this == SocketOperation.Open

private val DIALED = Dialed.Target(Dial("h", 443))
private val ENDPOINT = Dialed.Endpoint(SocketAddress(IpAddress("192.0.2.1"), Port(443)), Dial("h", 443))
private val NAME = Host("h") as Host.Name
private val STALL = LocalStall.Unsupported
private val EXHAUSTION = DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Unreadable)
private val DETAIL = PlatformDetail.Text("x")

/** One instance of every leaf. The `when` below is exhaustive, so a leaf added to the tree breaks this file until it is listed. */
private fun allLeaves(): List<TransportFailure> {
    val leaves =
        listOf(
            TransportFailure.Closed.ConnectionReset(),
            TransportFailure.Closed.BrokenPipe(),
            TransportFailure.Closed.EndOfStream,
            TransportFailure.Closed.EndUnconfirmed,
            TransportFailure.Closed.LinkLost(LossKind.Other),
            ClosedFault.Closed,
            ClosedFault.ClosedDuring(SocketOperation.Read),
            ClosedFault.ClosedAfterTransmissionError,
            ClosedFault.NotConnected,
            ClosedFault.LoopStopped,
            ClosedFault.WriteCancelledInFlight,
            ClosedFault.WriteFinished,
            ClosedFault.Answered(End.PeerFinished),
            ClosedFault.Platform(DETAIL),
            TransportFailure.Connect.Refused(DIALED),
            TransportFailure.Connect.NetworkUnreachable(DIALED),
            TransportFailure.Connect.HostUnreachable(DIALED),
            TransportFailure.Connect.LinkLost(DIALED, LossKind.DestroyedByOs),
            TransportFailure.Connect.ResetWhileConnecting(DIALED),
            TransportFailure.Connect.AccessDenied(DIALED, NetworkAccess.LocalNetwork),
            TransportFailure.Connect.HandshakeClosedByPeer(DIALED, 1L, "x"),
            TransportFailure.Connect.HandshakeClosedByPeerApplication(DIALED, 1L, "x"),
            TransportFailure.Connect.OutOfMemory(DIALED),
            TransportFailure.Connect.DescriptorsExhausted(DIALED, EXHAUSTION),
            TransportFailure.Connect.OsTimedOut(DIALED),
            TransportFailure.Connect.NoLocalPort(DIALED),
            TransportFailure.Connect.NotAllowed(ENDPOINT, DialRefusal.CloudInternal),
            TransportFailure.Connect.Unclassified(DIALED, DETAIL),
            TransportFailure.Listen.AddressInUse(LocalPort.At(Port(80))),
            TransportFailure.Listen.AddressNotLocal(),
            TransportFailure.Listen.PermissionDenied(LocalPort.At(Port(80))),
            TransportFailure.UnknownHost.NoAddress(NAME),
            TransportFailure.UnknownHost.ResolveFailed(NAME, ResolveFailure.NoNetwork),
            TransportFailure.Timeout.Connect(1.seconds, DIALED, STALL),
            TransportFailure.Timeout.CheckingAddress(1.seconds, DIALED, STALL),
            TransportFailure.Timeout.Handshake(STALL),
            TransportFailure.Timeout.Read(1.seconds, STALL),
            TransportFailure.Timeout.Write(1.seconds, STALL),
            TransportFailure.Timeout.StreamOpen(1.seconds, STALL),
            TransportFailure.Resource.OutOfMemory(),
            TransportFailure.Resource.DescriptorsExhausted(EXHAUSTION),
            TransportFailure.Tls.NoApplicationProtocol(emptyList<ApplicationProtocol>()),
            TransportFailure.Tls.CertificateHashPinning(CertificateHashPinningFailure.NoPeerCertificate),
            TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable),
            TlsFault.HandshakeFailed(DETAIL),
            TlsFault.CertificateInvalid(DETAIL),
            TlsFault.Platform(DETAIL),
            TlsFault.RefusedByPeer(TlsAlert(48), TlsIoPhase.Handshake),
            TlsFault.RefusedByPeer(TlsAlert(116), TlsIoPhase.Read),
            TlsFault.RefusedByPeerAs(listOf(TlsAlert(46), TlsAlert(116)), TlsIoPhase.Read),
            TlsFault.IoFailed(TlsIoPhase.Read, DETAIL),
            TlsFault.HandshakeTimedOut(1.seconds),
            TlsFault.SetupFailed(TlsSetupStep.Context),
            TlsFault.SetupFailed(TlsSetupStep.HandshakeThread),
            TlsFault.TrustStoreNotLoaded(emptyList()),
            TlsFault.ApplicationProtocolNotOffered("h2"),
            TlsFault.ApplicationProtocolUnrecognised,
            TlsFault.NotATlsVersion("x"),
            TlsFault.NotATlsWireVersion(0),
            TlsFault.CertificateTooLarge(1.bytes),
            TlsFault.ServerNameNotTaken("a_b.test"),
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(1), DETAIL),
            IoFault.CallRejected(SocketOperation.Connect, PlatformCode.Errno(22), DETAIL),
            IoFault.ConnectCancelled,
            IoFault.SendAllocationFailed(1.bytes),
            IoFault.NoEphemeralPort(1, PlatformDetail.None, IoFault.PortUnavailable(Port(1), PlatformDetail.None)),
            IoFault.BufferNotAddressable,
            IoFault.PortUnavailable(Port(1), DETAIL),
            IoFault.InvalidAddress("x"),
            IoFault.ConnectionNotCreated,
            IoFault.ListenerNotConfigured,
            IoFault.StreamFailed(End.PeerFinished),
        )
    leaves.forEach { leaf -> check(leafName(leaf).isNotEmpty()) }
    return leaves
}

private fun leafName(leaf: TransportFailure): String =
    when (leaf) {
        is TransportFailure.Closed.ConnectionReset -> "ConnectionReset"
        is TransportFailure.Closed.BrokenPipe -> "BrokenPipe"
        TransportFailure.Closed.EndOfStream -> "EndOfStream"
        TransportFailure.Closed.EndUnconfirmed -> "EndUnconfirmed"
        is TransportFailure.Closed.LinkLost -> "LinkLost"
        ClosedFault.Closed -> "Closed"
        is ClosedFault.ClosedDuring -> "ClosedDuring"
        ClosedFault.ClosedAfterTransmissionError -> "ClosedAfterTransmissionError"
        ClosedFault.NotConnected -> "NotConnected"
        ClosedFault.LoopStopped -> "LoopStopped"
        ClosedFault.WriteCancelledInFlight -> "WriteCancelledInFlight"
        ClosedFault.WriteFinished -> "WriteFinished"
        is ClosedFault.Answered -> "Answered"
        is ClosedFault.Platform -> "ClosedPlatform"
        is TransportFailure.Connect.Refused -> "Refused"
        is TransportFailure.Connect.NetworkUnreachable -> "NetworkUnreachable"
        is TransportFailure.Connect.HostUnreachable -> "HostUnreachable"
        is TransportFailure.Connect.ResetWhileConnecting -> "ResetWhileConnecting"
        is TransportFailure.Connect.LinkLost -> "ConnectLinkLost"
        is TransportFailure.Connect.AccessDenied -> "AccessDenied"
        is TransportFailure.Connect.HandshakeClosedByPeer -> "HandshakeClosedByPeer"
        is TransportFailure.Connect.HandshakeClosedByPeerApplication -> "HandshakeClosedByPeerApplication"
        is TransportFailure.Connect.OutOfMemory -> "ConnectOutOfMemory"
        is TransportFailure.Connect.DescriptorsExhausted -> "ConnectDescriptorsExhausted"
        is TransportFailure.Connect.OsTimedOut -> "OsTimedOut"
        is TransportFailure.Connect.NoLocalPort -> "NoLocalPort"
        is TransportFailure.Connect.NotAllowed -> "NotAllowed"
        is TransportFailure.Connect.Unclassified -> "Unclassified"
        is TransportFailure.Listen.AddressInUse -> "AddressInUse"
        is TransportFailure.Listen.AddressNotLocal -> "AddressNotLocal"
        is TransportFailure.Listen.PermissionDenied -> "PermissionDenied"
        is TransportFailure.UnknownHost.NoAddress -> "NoAddress"
        is TransportFailure.UnknownHost.ResolveFailed -> "ResolveFailed"
        is TransportFailure.Timeout.Connect -> "TimeoutConnect"
        is TransportFailure.Timeout.CheckingAddress -> "TimeoutCheckingAddress"
        is TransportFailure.Timeout.Handshake -> "TimeoutHandshake"
        is TransportFailure.Timeout.Read -> "TimeoutRead"
        is TransportFailure.Timeout.Write -> "TimeoutWrite"
        is TransportFailure.Timeout.StreamOpen -> "TimeoutStreamOpen"
        is TransportFailure.Resource.OutOfMemory -> "ResourceOutOfMemory"
        is TransportFailure.Resource.DescriptorsExhausted -> "ResourceDescriptorsExhausted"
        is TransportFailure.Tls.NoApplicationProtocol -> "NoApplicationProtocol"
        is TransportFailure.Tls.CertificateHashPinning -> "CertificateHashPinning"
        is TransportFailure.Tls.ServerCertificateRejected -> "ServerCertificateRejected"
        is TransportFailure.Tls.ClientCertificateRejected -> "ClientCertificateRejected"
        is TransportFailure.Tls.IdentityUnusable -> "IdentityUnusable"
        is TlsFault.HandshakeFailed -> "HandshakeFailed"
        is TlsFault.CertificateInvalid -> "CertificateInvalid"
        is TlsFault.Platform -> "TlsPlatform"
        is TlsFault.RefusedByPeer -> "RefusedByPeer"
        is TlsFault.RefusedByPeerAs -> "RefusedByPeerAs"
        is TlsFault.IoFailed -> "IoFailed"
        is TlsFault.HandshakeTimedOut -> "HandshakeTimedOut"
        is TlsFault.SetupFailed -> "SetupFailed"
        is TlsFault.TrustStoreNotLoaded -> "TrustStoreNotLoaded"
        is TlsFault.ApplicationProtocolNotOffered -> "ApplicationProtocolNotOffered"
        TlsFault.ApplicationProtocolUnrecognised -> "ApplicationProtocolUnrecognised"
        is TlsFault.NotATlsVersion -> "NotATlsVersion"
        is TlsFault.NotATlsWireVersion -> "NotATlsWireVersion"
        is TlsFault.CertificateTooLarge -> "CertificateTooLarge"
        is TlsFault.ServerNameNotTaken -> "ServerNameNotTaken"
        is IoFault.Unmapped -> "Unmapped"
        is IoFault.CallRejected -> "CallRejected"
        IoFault.ConnectCancelled -> "ConnectCancelled"
        is IoFault.SendAllocationFailed -> "SendAllocationFailed"
        is IoFault.NoEphemeralPort -> "NoEphemeralPort"
        IoFault.BufferNotAddressable -> "BufferNotAddressable"
        is IoFault.PortUnavailable -> "PortUnavailable"
        is IoFault.InvalidAddress -> "InvalidAddress"
        IoFault.ConnectionNotCreated -> "ConnectionNotCreated"
        IoFault.ListenerNotConfigured -> "ListenerNotConfigured"
        is IoFault.StreamFailed -> "StreamFailed"
    }
