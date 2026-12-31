@file:OptIn(
    InternalSocketApi::class,
    InternalIoApi::class,
    InternalOutcomeApi::class,
    com.ditchoom.outcome.ProtocolAuthor::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.transport

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.UnnamedFailure
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.sansio.ScopeEnd
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * The names of what an open and a bind can fail with. The three `when`s have no `else`: a group added to a type is a compile error here until it
 * is handled. Each engine fault of an open or a bind comes out as its one case, and what is not a fault of an open is never an exception.
 */
class OpenFailureNamesTests {
    private val dialed: Dialed = Dialed.Target(Dial("example.test", 443))
    private val at = BindTo.loopback(LocalPort.At(Port(8080)))

    @AfterTest
    fun restoreSink() {
        UnnamedFailures.sink = {}
    }

    private fun NotOpened.group(): String =
        when (this) {
            is NotOpened.NameNotFound -> "NameNotFound"
            is NotOpened.NoNetwork -> "NoNetwork"
            is NotOpened.NoAnswer -> "NoAnswer"
            is NotOpened.TurnedAway -> "TurnedAway"
            is NotOpened.NotSecure -> "NotSecure"
            is NotOpened.NotAllowed -> "NotAllowed"
            is NotOpened.NothingLeft -> "NothingLeft"
            is NotOpened.BadSetup -> "BadSetup"
            is NotOpened.OwnerEnded -> "OwnerEnded"
            is NotOpened.NotKnown -> "NotKnown"
        }

    private fun UdpNotOpened.group(): String =
        when (this) {
            is NotOpened.NameNotFound -> "NameNotFound"
            is NotOpened.NoNetwork -> "NoNetwork"
            is NotOpened.NotAllowed -> "NotAllowed"
            is NotOpened.NothingLeft -> "NothingLeft"
            is NotOpened.BadSetup -> "BadSetup"
            is NotOpened.OwnerEnded -> "OwnerEnded"
            is NotOpened.NotKnown -> "NotKnown"
        }

    private fun NotBound.group(): String =
        when (this) {
            is NotBound.PortTaken -> "PortTaken"
            is NotBound.NoSuchAddress -> "NoSuchAddress"
            is NotBound.NotAllowed -> "NotAllowed"
            is NotBound.NothingLeft -> "NothingLeft"
            is NotBound.BadSetup -> "BadSetup"
            is NotBound.OwnerEnded -> "OwnerEnded"
            is NotBound.NotKnown -> "NotKnown"
        }

    private fun open(why: TransportFailure): NotOpened = NotOpened(why, dialed)

    private fun bind(why: TransportFailure): NotBound = NotBound(at, why)

    @Test
    fun everyFaultOfAnOpenIsItsCase() {
        assertIs<NotOpened.TurnedAway.PortClosed>(open(TransportFailure.Connect.Refused(dialed)))
        assertIs<NotOpened.TurnedAway.Reset>(open(TransportFailure.Connect.ResetWhileConnecting(dialed)))
        assertIs<NotOpened.TurnedAway.Reset>(open(TransportFailure.Closed.ConnectionReset()))
        assertIs<NotOpened.TurnedAway.HandshakeClosedByPeer>(open(TransportFailure.Connect.HandshakeClosedByPeer(dialed, 1L, "no")))
        assertIs<NotOpened.TurnedAway.HandshakeClosedByPeerApplication>(
            open(TransportFailure.Connect.HandshakeClosedByPeerApplication(dialed, 1L, "no")),
        )
        assertIs<NotOpened.NoNetwork.NetworkUnreachable>(open(TransportFailure.Connect.NetworkUnreachable(dialed)))
        assertIs<NotOpened.NoAnswer.HostUnreachable>(open(TransportFailure.Connect.HostUnreachable(dialed)))
        assertIs<NotOpened.NoAnswer.Silent>(open(TransportFailure.Timeout.Connect(1.seconds, dialed, LocalStall.Unsupported)))
        assertIs<NotOpened.NameNotFound.NoAddress>(open(TransportFailure.UnknownHost.NoAddress(Host("nosuch.invalid") as Host.Name)))
        assertIs<NotOpened.NothingLeft.OutOfMemory>(open(TransportFailure.Resource.OutOfMemory()))
        assertIs<NotOpened.NothingLeft.NoSocket>(open(TransportFailure.Resource.NoSocket()))
        assertIs<NotOpened.NotKnown.SystemSaid>(open(TransportFailure.Closed.EndOfStream))
        assertSame(ScopeEnd.Cancelled, assertIs<ScopeEnded>(open(IoFault.ConnectCancelled)).by)
    }

    @Test
    fun everyFaultOfABindIsItsCase() {
        assertEquals(
            LocalPort.At(Port(8080)),
            assertIs<NotBound.PortTaken.AddressInUse>(bind(TransportFailure.Listen.AddressInUse(at.port))).port,
        )
        assertIs<NotBound.NoSuchAddress.AddressNotLocal>(bind(TransportFailure.Listen.AddressNotLocal()))
        assertIs<NotBound.NotAllowed.SystemForbids>(bind(TransportFailure.Listen.PermissionDenied(at.port)))
        assertIs<NotBound.NothingLeft.OutOfMemory>(bind(TransportFailure.Resource.OutOfMemory()))
        assertIs<NotBound.NothingLeft.NoSocket>(bind(TransportFailure.Resource.NoSocket()))
    }

    @Test
    fun theGroupsAreTheOnesTheTypesName() {
        assertEquals("TurnedAway", open(TransportFailure.Connect.Refused(dialed)).group())
        assertEquals("NoAnswer", open(TransportFailure.Connect.HostUnreachable(dialed)).group())
        assertEquals("NotKnown", (OwnCodeThrew(IllegalStateException("x")) as NotOpened).group())
        assertEquals("NotAllowed", (Intercepted(TransportFailure.Resource.OutOfMemory()) as NotOpened).group())
        assertEquals("BadSetup", (OptionRefused(TransportFailure.Resource.OutOfMemory()) as NotOpened).group())
        assertEquals("OwnerEnded", (ScopeEnded(ScopeEnd.Cancelled) as NotOpened).group())
        assertEquals("NothingLeft", UdpNotOpened(TransportFailure.Resource.NoSocket(), dialed).group())
        assertEquals("PortTaken", bind(TransportFailure.Listen.AddressInUse(at.port)).group())
        assertEquals("NotKnown", OwnCodeThrew(IllegalStateException("x")).let { it as NotBound }.group())
        assertEquals("OwnerEnded", (ScopeEnded(ScopeEnd.Cancelled) as NotBound).group())
    }

    /** What an app's own code says to stop an open is a case of its own, and nothing an engine said. */
    @Test
    fun anInterceptorsFailureIsInterceptedAndACodeThatThrewIsOwnCodeThrew() {
        val stop = TransportFailure.Resource.OutOfMemory()
        assertSame(stop, assertIs<Intercepted>(notOpenedOf(Intercepted(stop), dialed)).why)
        val thrown = IllegalStateException("a loop threw")
        assertSame(thrown, assertIs<OwnCodeThrew>(notOpenedOf(End.Threw(thrown), dialed)).cause)
        assertSame(thrown, assertIs<OwnCodeThrew>(notBoundOf(End.Threw(thrown), at)).cause)
    }

    /** The pace of a reconnect: a refused or unanswered dial is retried slowly, and an own failure never is. */
    @Test
    fun theCasesThatWereRefusedDialsStillAre() {
        assertIs<RefusedDial>(open(TransportFailure.Connect.Refused(dialed)))
        assertIs<RefusedDial>(open(TransportFailure.Timeout.Connect(1.seconds, dialed, LocalStall.Unsupported)))
        assertIs<RefusedDial>(open(TransportFailure.Connect.NetworkUnreachable(dialed)))
        val own: List<Failure> =
            listOf(
                ScopeEnded(ScopeEnd.Cancelled),
                OwnCodeThrew(IllegalStateException()),
                Intercepted(TransportFailure.Resource.OutOfMemory()),
            )
        for (failure in own) assertEquals(false, failure is RefusedDial, "$failure")
    }

    /** Something no open can say is an engine's defect: it is told, the test kits make it a failure of the test, and an app is given a case, not an exception. */
    @Test
    fun aFailureNoOpenCanSayIsToldAndAnsweredAsWhatTheSystemSaid() {
        class Strange : Failure {
            override val kind: FailureKind get() = FailureKind.unexpected
        }

        val told = mutableListOf<UnnamedFailure>()
        UnnamedFailures.sink = { told += it }
        val strange = Strange()
        assertIs<NotOpened.NotKnown.SystemSaid>(notOpenedOf(strange, dialed))
        assertIs<NotBound.NotKnown.SystemSaid>(notBoundOf(strange, at))
        assertEquals(2, told.size)
        UnnamedFailures.failTests()
        assertFailsWith<UnnamedFailure> { notOpenedOf(strange, dialed) }
        assertFailsWith<UnnamedFailure> { notBoundOf(strange, at) }
    }

    /** A datagram open has no peer to answer it: what only a peer can say is not a case of it. */
    @Test
    fun aDatagramOpenIsNeverTurnedAwayByAPeer() {
        UnnamedFailures.sink = {}
        val case = udpNotOpenedOf(TransportFailure.Connect.Refused(dialed), dialed)
        assertIs<NotOpened.NotKnown.SystemSaid>(case)
    }

    /** A link that was lost while the open was under way says why, as the case that holds the reason: it is no `SystemSaid`. */
    @Test
    fun aLostLinkIsTheCaseThatSaysWhy() {
        val lost = assertIs<NotOpened.NoNetwork.LinkLost>(open(TransportFailure.Closed.LinkLost(LossKind.NetworkGone)))
        assertEquals(LossKind.NetworkGone, lost.why)
        assertEquals(FailureKind.noConnection, lost.kind)
    }

    /** Every other leaf of `Closed` is named, and the system's words keep the kind they had. */
    @Test
    fun theClosedLeavesNoOpenHasACaseForKeepTheirKind() {
        for (closed in listOf(
            TransportFailure.Closed.BrokenPipe(),
            TransportFailure.Closed.EndOfStream,
            TransportFailure.Closed.EndUnconfirmed,
        )) {
            assertEquals(closed.kind, assertIs<NotOpened.NotKnown.SystemSaid>(open(closed)).kind, "$closed")
            assertEquals(closed.kind, assertIs<NotBound.NotKnown.SystemSaid>(bind(closed)).kind, "$closed")
        }
        assertIs<ScopeEnded>(open(ClosedFault.LoopStopped))
        assertIs<ScopeEnded>(bind(ClosedFault.LoopStopped))
    }

    /** A server that settled on a protocol we did not offer broke the protocol: that is no refusal of what we offered, and it stays `peerBroken`. */
    @Test
    fun aServerThatSettledOnAProtocolWeDidNotOfferBrokeTheProtocol() {
        for (fault in listOf(TlsFault.ApplicationProtocolNotOffered("h2"), TlsFault.ApplicationProtocolUnrecognised)) {
            val case = open(fault)
            assertSame(fault, assertIs<NotOpened.NotSecure.HandshakeFailed>(case, "$fault").fault)
            assertEquals(FailureKind.peerBroken, case.kind, "$fault")
        }
    }

    /** The wait of an open is a number where a bound of ours ended it, and says so where the system's own did. */
    @Test
    fun theWaitOfAnOpenIsNeverNull() {
        val connect = assertIs<NotOpened.NoAnswer.Silent>(open(TransportFailure.Timeout.Connect(3.seconds, dialed, LocalStall.Unsupported)))
        assertEquals(Waited.Of(3.seconds), connect.waited)
        assertEquals(Waited.Of(4.seconds), assertIs<NotOpened.NoAnswer.Silent>(open(TlsFault.HandshakeTimedOut(4.seconds))).waited)
        assertSame(
            Waited.AsLongAsTheSystemDoes,
            assertIs<NotOpened.NoAnswer.Silent>(open(TransportFailure.Connect.OsTimedOut(dialed))).waited,
        )
    }
}
