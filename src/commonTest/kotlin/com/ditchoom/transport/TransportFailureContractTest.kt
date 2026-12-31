@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceKind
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
import com.ditchoom.io.OurSide
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.retry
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

/** The shared failure-tree contract over every leaf of [TransportFailure], plus what each family's kinds promise. */
class TransportFailureContractTest : FailureTreeContract() {
    override val leaves: List<Failure> = allLeaves()

    override fun exceptionOf(leaf: Failure): Throwable = TransportException(leaf as TransportFailure)

    override fun messageOf(leaf: Failure): String = (leaf as TransportFailure).description

    @Test
    fun aResetSaysThatThereIsNoConnectionWheneverItCame() {
        assertEquals<FailureKind>(FailureKind.noConnection, TransportFailure.Connect.ResetWhileConnecting(DIALED).kind)
        assertEquals<FailureKind>(FailureKind.noConnection, TransportFailure.Closed.ConnectionReset().kind)
    }

    /** What a write had out as its bound passed is said by both faces of the failure, the thrown one and the answered one. */
    @Test
    fun aWritesTimeoutKeepsWhatWasOutOnItsWayFromAnAnswerToAThrowAndBack() {
        for (out in listOf(0L, 7L, 3_000_000_000L)) {
            val thrown = DeadlinePassed(out).asWriteException(1.seconds)
            assertEquals(out, assertIs<TransportFailure.Timeout.Write>(thrown.failure).bytesTaken)
            assertEquals(out, assertIs<DeadlinePassed>(thrown.asFailure(OurSide.Open)).bytesTaken)
        }
    }

    private fun notAllowed(why: DialRefusal) = TransportFailure.Connect.NotAllowed(ENDPOINT, why)

    @Test
    fun anAddressTheCheckRefusedIsRefusedAgainAndOneTheNetworkSaidNothingOfIsNot() {
        for (why in listOf(
            DialRefusal.NotPublic(IpKind.Private),
            DialRefusal.CloudInternal,
            DialRefusal.Stated("no"),
        )) {
            assertEquals<FailureKind>(FailureKind.declined, notAllowed(why).kind, "$why")
        }
        assertEquals<FailureKind>(
            FailureKind.unexpected,
            notAllowed(DialRefusal.CheckThrew(IllegalStateException())).kind,
            "a check that threw said nothing",
        )
        val unheard = notAllowed(DialRefusal.TranslationUnknown(ResolveFailure.TimedOut))
        assertEquals<FailureKind>(FailureKind.noConnection, unheard.kind)
    }

    /** A session's plan dials on at its usual pace, 30 seconds at the most, after a refusal the network caused, and more and more slowly after the check's own. */
    @OptIn(ExperimentalSansIoApi::class)
    @Test
    fun aSessionDialsOnAtItsUsualPaceWhenTheNetworkSaidNothingOfTheAddress() {
        fun longest(why: DialRefusal): Duration =
            Reconnect.Exponential
                .decide(NotOpened(notAllowed(why), ENDPOINT), 20, Nanos(0))
                .fold({ error("gave up") }, { it.raw.nanoseconds })
        assertTrue(longest(DialRefusal.TranslationUnknown(ResolveFailure.TimedOut)) in 15.seconds..30.seconds)
        assertTrue(longest(DialRefusal.CloudInternal) in 5.minutes..10.minutes)
    }

    /** Why a lookup had no answer: only the device itself says that it is offline. */
    @Test
    fun aNameWithoutAnAnswerSaysWhatIsKnown() {
        fun kind(why: ResolveFailure) = TransportFailure.UnknownHost.ResolveFailed(NAME, why).kind
        assertEquals<FailureKind>(FailureKind.busy, kind(ResolveFailure.NotAsked))
        assertEquals<FailureKind>(FailureKind.offline, kind(ResolveFailure.NoNetwork))
        for (why in listOf(ResolveFailure.NotFound, ResolveFailure.Unexplained, ResolveFailure.TimedOut, ResolveFailure.Os(1))) {
            assertEquals<FailureKind>(FailureKind.noConnection, kind(why), "$why")
        }
    }

    /** A platform without a resolver has none tomorrow either: waiting for another network would be waiting for ever. */
    @Test
    fun aPlatformWithoutAResolverIsNoReasonToWaitForANetwork() {
        val none = TransportFailure.UnknownHost.ResolveFailed(NAME, ResolveFailure.Unsupported)
        assertEquals<FailureKind>(FailureKind.wrongCall, none.kind)
        assertEquals<Retry>(Retry.NotAsIs, none.kind.retry)
    }

    /** An error nobody has named ends the read or the write, and its number is still there to be told and logged. */
    @Test
    fun anUnknownErrorOfAReadKeepsItsNumber() {
        for (unnamed in listOf(
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(121), DETAIL),
            IoFault.CallRejected(SocketOperation.Write, PlatformCode.Errno(22), DETAIL),
            TransportFailure.Resource.OutOfMemory(),
            ClosedFault.Platform(DETAIL),
        )) {
            val end = assertIs<End.Lost>(TransportException(unnamed).asFailure(OurSide.Open))
            assertEquals(LossKind.Other, end.why)
            assertEquals<Failure>(unnamed, assertIs<LossCause.Failed>(end.cause).failure)
            assertTrue(unnamed.toString() in end.toString(), end.toString())
        }
    }

    /** A close this side made under a call says nothing of the link but that it is gone. */
    @Test
    fun ourOwnCloseUnderACallIsNoFailureOfTheLink() {
        assertIs<End.WeClosed>(TransportException(ClosedFault.Closed).asFailure(OurSide.Open))
        val during = TransportException(ClosedFault.ClosedDuring(SocketOperation.Read))
        assertIs<End.WeClosed>(during.asFailure(OurSide.Closed))
        assertEquals<LossCause>(LossCause.Unnamed, assertIs<End.Lost>(during.asFailure(OurSide.Open)).cause)
    }

    /** The network of this link went, and another may be there already (Wi-Fi to mobile data): the next dial says whether the device is offline. */
    @Test
    fun aLostLinkIsNoConnectionWhicheverWayItWasLost() {
        for (why in listOf(LossKind.NetworkGone, LossKind.PeerUnanswered, LossKind.DestroyedByOs)) {
            assertEquals<FailureKind>(FailureKind.noConnection, TransportFailure.Closed.LinkLost(why).kind, "$why")
            assertEquals<FailureKind>(FailureKind.noConnection, TransportFailure.Connect.LinkLost(DIALED, why).kind, "$why")
        }
        assertEquals("PeerUnanswered", LossKind.PeerUnanswered.toString())
        assertEquals("DestroyedByOs", LossKind.DestroyedByOs.toString())
    }

    @Test
    fun aLostLinkIsEqualByItsKindAndKeepsThePlatformsWords() {
        assertEquals(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered), TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered))
        val leaf = TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.Text("errno=110"))
        assertTrue("errno=110" in leaf.description, leaf.description)
    }

    @Test
    fun aConnectLinkLostIsEqualByItsKindAndKeepsThePlatformsWords() {
        val leaf = TransportFailure.Connect.LinkLost(DIALED, LossKind.DestroyedByOs, PlatformDetail.Text("errno=103"))
        assertEquals(leaf, TransportFailure.Connect.LinkLost(DIALED, LossKind.DestroyedByOs, PlatformDetail.Text("errno=103")))
        assertTrue("errno=103" in leaf.description, leaf.description)
    }

    /** Each names the switch, where there is one, and nothing of ours asks again before a person changed it. */
    @Test
    fun everyWithheldAccessNamesWhatAPersonCanDo() {
        val actions =
            mapOf(
                NetworkAccess.LocalNetwork to UserAction.AllowLocalNetwork,
                NetworkAccess.CellularData to UserAction.AllowCellular,
                NetworkAccess.WifiData to UserAction.AllowWifi,
                NetworkAccess.SystemPolicy to UserAction.ChangeSystemPolicy,
                NetworkAccess.RoutePolicy to UserAction.ChangeSystemPolicy,
            )
        NetworkAccess.entries.forEach { access ->
            val leaf = TransportFailure.Connect.AccessDenied(DIALED, access)
            assertEquals<FailureKind>(FailureKind.needsUser(actions.getValue(access)), leaf.kind, "$access")
            assertEquals<Retry>(Retry.AfterUser, leaf.kind.retry, "$access")
        }
    }

    @Test
    fun theTwoPolicyAccessesSayWhatRefuses() {
        val said = listOf(NetworkAccess.SystemPolicy, NetworkAccess.RoutePolicy).map { it.description }
        assertEquals(said.size, said.toSet().size)
        assertTrue(said.all { it.isNotBlank() })
    }

    /** What nobody has named yet is the app's to report, never the user's to wait for. */
    @Test
    fun whatNobodyNamedIsUnexpectedWhereverItHappened() {
        SocketOperation.entries.forEach { site ->
            assertEquals<FailureKind>(FailureKind.unexpected, IoFault.Unmapped(site, PlatformCode.Errno(1)).kind, "$site")
            assertEquals<FailureKind>(FailureKind.unexpected, IoFault.CallRejected(site, PlatformCode.Errno(1)).kind, "$site")
        }
        assertEquals(
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)),
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)),
        )
        assertTrue(
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5)) != IoFault.Unmapped(SocketOperation.Write, PlatformCode.Errno(5)),
        )
    }

    /** A log line says which group a failure is of: `Connect` alone is a timeout and an area, and two areas have a `NoAllowedNetwork`. */
    @Test
    fun everyFailurePrintsItsWholePath() {
        for (leaf in allLeaves()) {
            val group =
                when (leaf) {
                    is TransportFailure.Closed -> "Closed"
                    is TransportFailure.Connect -> "Connect"
                    is TransportFailure.Listen -> "Listen"
                    is TransportFailure.UnknownHost -> "UnknownHost"
                    is TransportFailure.Timeout -> "Timeout"
                    is TransportFailure.Resource -> "Resource"
                    is TransportFailure.Tls -> "Tls"
                    is TransportFailure.Io -> "Io"
                }
            assertEquals("Failure/Socket/$group/${leaf::class.simpleName}", leaf.toString().substringBefore('('))
        }
    }

    /** The address stands once in the text, whether the reason names it or not. */
    @Test
    fun aDialThatFailedSaysWhereItWasGoingOnce() {
        val reasons =
            listOf(
                TransportFailure.Connect.Refused(DIALED),
                TransportFailure.Timeout.Connect(1.seconds, DIALED, STALL),
                TransportFailure.Timeout.CheckingAddress(1.seconds, DIALED, STALL),
                TransportFailure.Timeout.Handshake(STALL),
                TransportFailure.Resource.NoSocket(),
            )
        for (why in reasons) {
            val said = NotOpened(why, DIALED).toString()
            assertEquals(2, said.split(DIALED.toString()).size, said)
            assertTrue(said.startsWith("Failure/NotOpened/"), said)
        }
    }

    @Test
    fun theExceptionDerivesItsMessageFromTheFailure() {
        assertEquals("Connection refused by peer: $DIALED", TransportException(TransportFailure.Connect.Refused(DIALED)).message)
    }
}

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
            TransportFailure.Connect.NoAllowedNetwork(ENDPOINT, NetworkRefusal.NoneIsHere),
            TransportFailure.Connect.Unclassified(DIALED, DETAIL),
            TransportFailure.Listen.AddressInUse(LocalPort.At(Port(80))),
            TransportFailure.Listen.AddressNotLocal(),
            TransportFailure.Listen.PermissionDenied(LocalPort.At(Port(80))),
            TransportFailure.Listen.NoAllowedNetwork(AllowedNetworks.only(InterfaceKind.Wifi), NetworkRefusal.NoneIsHere),
            TransportFailure.Closed.NetworkLost(ConnectionNetwork.Known(InterfaceKind.Wifi), NetworkEnd.Gone),
            TransportFailure.Listen.ChoosesNoNetwork(AllowedNetworks.only(InterfaceKind.Wifi)),
            TransportFailure.UnknownHost.NoAddress(NAME),
            TransportFailure.UnknownHost.ResolveFailed(NAME, ResolveFailure.NoNetwork),
            TransportFailure.Timeout.Connect(1.seconds, DIALED, STALL),
            TransportFailure.Timeout.CheckingAddress(1.seconds, DIALED, STALL),
            TransportFailure.Timeout.Handshake(STALL),
            TransportFailure.Timeout.Read(1.seconds, STALL),
            TransportFailure.Timeout.Write(1.seconds, STALL, bytesTaken = 0),
            TransportFailure.Resource.OutOfMemory(),
            TransportFailure.Resource.DescriptorsExhausted(EXHAUSTION),
            TransportFailure.Resource.NoSocket(),
            TransportFailure.Tls.NoApplicationProtocol(emptyList<ApplicationProtocol>()),
            TransportFailure.Tls.CertificateHashPinning(CertificateHashPinningFailure.NoPeerCertificate),
            TransportFailure.Tls.KeyNotPinned(emptyList(), emptySet()),
            TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            TransportFailure.Tls.ClientCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable),
            TlsFault.HandshakeFailed(DETAIL),
            TlsFault.CertificateInvalid(DETAIL),
            TlsFault.Platform(DETAIL),
            TlsFault.IdentityNotMade(DETAIL),
            TlsFault.RefusedByPeer(TlsAlert(48), TlsIoPhase.Handshake),
            TlsFault.RefusedByPeer(TlsAlert(116), TlsIoPhase.Read),
            TlsFault.RefusedByPeerAs(listOf(TlsAlert(46), TlsAlert(116)), TlsIoPhase.Read),
            TlsFault.IoFailed(TlsIoPhase.Read, DETAIL),
            TlsFault.HandshakeTimedOut(1.seconds),
            TlsFault.SetupFailed(TlsSetupStep.Context),
            TlsFault.SetupFailed(TlsSetupStep.HandshakeThread),
            TlsFault.TrustStoreNotLoaded(emptyList()),
            TlsFault.SystemRootsNotListed("--use-openssl-ca"),
            TlsFault.ApplicationProtocolNotOffered("h2"),
            TlsFault.ApplicationProtocolUnrecognised,
            TlsFault.NotATlsVersion("x"),
            TlsFault.NotATlsWireVersion(0),
            TlsFault.CertificateTooLarge(1.bytes),
            TlsFault.ServerNameNotTaken("a_b.test"),
            TlsFault.NotBuiltYet,
            IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(1), DETAIL),
            IoFault.CallRejected(SocketOperation.Connect, PlatformCode.Errno(22), DETAIL),
            IoFault.ConnectCancelled,
            IoFault.SendAllocationFailed(1.bytes),
            IoFault.NoEphemeralPort(1, PlatformDetail.None, IoFault.PortUnavailable(Port(1), PlatformDetail.None)),
            IoFault.BufferNotAddressable,
            IoFault.PortUnavailable(Port(1), DETAIL),
            IoFault.InvalidAddress("x"),
            IoFault.ConnectionNotCreated,
            IoFault.NoSockets,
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
        is TransportFailure.Connect.NoAllowedNetwork -> "NoAllowedNetwork"
        is TransportFailure.Connect.Unclassified -> "Unclassified"
        is TransportFailure.Listen.AddressInUse -> "AddressInUse"
        is TransportFailure.Listen.AddressNotLocal -> "AddressNotLocal"
        is TransportFailure.Listen.PermissionDenied -> "PermissionDenied"
        is TransportFailure.Listen.NoAllowedNetwork -> "NotBoundOnANetwork"
        is TransportFailure.Closed.NetworkLost -> "NetworkLost"
        is TransportFailure.Listen.ChoosesNoNetwork -> "ChoosesNoNetwork"
        is TransportFailure.UnknownHost.NoAddress -> "NoAddress"
        is TransportFailure.UnknownHost.ResolveFailed -> "ResolveFailed"
        is TransportFailure.Timeout.Connect -> "TimeoutConnect"
        is TransportFailure.Timeout.CheckingAddress -> "TimeoutCheckingAddress"
        is TransportFailure.Timeout.Handshake -> "TimeoutHandshake"
        is TransportFailure.Timeout.Read -> "TimeoutRead"
        is TransportFailure.Timeout.Write -> "TimeoutWrite"
        is TransportFailure.Resource.OutOfMemory -> "ResourceOutOfMemory"
        is TransportFailure.Resource.DescriptorsExhausted -> "ResourceDescriptorsExhausted"
        is TransportFailure.Resource.NoSocket -> "ResourceNoSocket"
        is TransportFailure.Tls.NoApplicationProtocol -> "NoApplicationProtocol"
        is TransportFailure.Tls.CertificateHashPinning -> "CertificateHashPinning"
        is TransportFailure.Tls.KeyNotPinned -> "KeyNotPinned"
        is TransportFailure.Tls.ServerCertificateRejected -> "ServerCertificateRejected"
        is TransportFailure.Tls.ClientCertificateRejected -> "ClientCertificateRejected"
        is TransportFailure.Tls.IdentityUnusable -> "IdentityUnusable"
        is TlsFault.HandshakeFailed -> "HandshakeFailed"
        is TlsFault.CertificateInvalid -> "CertificateInvalid"
        is TlsFault.Platform -> "TlsPlatform"
        is TlsFault.IdentityNotMade -> "IdentityNotMade"
        is TlsFault.RefusedByPeer -> "RefusedByPeer"
        is TlsFault.RefusedByPeerAs -> "RefusedByPeerAs"
        is TlsFault.IoFailed -> "IoFailed"
        is TlsFault.HandshakeTimedOut -> "HandshakeTimedOut"
        is TlsFault.SetupFailed -> "SetupFailed"
        is TlsFault.TrustStoreNotLoaded -> "TrustStoreNotLoaded"
        is TlsFault.SystemRootsNotListed -> "SystemRootsNotListed"
        is TlsFault.ApplicationProtocolNotOffered -> "ApplicationProtocolNotOffered"
        TlsFault.ApplicationProtocolUnrecognised -> "ApplicationProtocolUnrecognised"
        is TlsFault.NotATlsVersion -> "NotATlsVersion"
        is TlsFault.NotATlsWireVersion -> "NotATlsWireVersion"
        is TlsFault.CertificateTooLarge -> "CertificateTooLarge"
        is TlsFault.ServerNameNotTaken -> "ServerNameNotTaken"
        TlsFault.NotBuiltYet -> "NotBuiltYet"
        is IoFault.Unmapped -> "Unmapped"
        is IoFault.CallRejected -> "CallRejected"
        IoFault.ConnectCancelled -> "ConnectCancelled"
        is IoFault.SendAllocationFailed -> "SendAllocationFailed"
        is IoFault.NoEphemeralPort -> "NoEphemeralPort"
        IoFault.BufferNotAddressable -> "BufferNotAddressable"
        is IoFault.PortUnavailable -> "PortUnavailable"
        is IoFault.InvalidAddress -> "InvalidAddress"
        IoFault.ConnectionNotCreated -> "ConnectionNotCreated"
        IoFault.NoSockets -> "NoSockets"
        IoFault.ListenerNotConfigured -> "ListenerNotConfigured"
        is IoFault.StreamFailed -> "StreamFailed"
    }
