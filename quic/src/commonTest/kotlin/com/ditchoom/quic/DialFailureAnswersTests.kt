@file:OptIn(InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Port
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramRefusal.Address
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.retry
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OwnCodeThrew
import com.ditchoom.transport.SilentPhase
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Waited
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/**
 * What a dial's last end is answered as. [TransportFailure.Connect.Refused] is the network's answer, ECONNREFUSED or an ICMP
 * port-unreachable: a peer that answered the handshake with a CONNECTION_CLOSE is never reported as refused or unreachable.
 */
class DialFailureAnswersTests {
    private val dialed = Dialed.Target(Dial("example.test", 443))
    private val offered = listOf(ApplicationProtocol("h3"))

    private fun answer(end: QuicConnectionEnd) = end.dialFailure(offered, dialed)

    private fun why(end: QuicConnectionEnd): NotOpened = assertIs<NotOpened>(answer(end))

    /** A loop or a call of ours that threw ends an open connection with `End.Threw`, and a dial too: the caller gets an answer, not a throw. */
    @Test
    fun aDialThatADefectEndedIsAnswered() {
        val thrown = IllegalStateException("a loop threw")
        assertSame(thrown, assertIs<OwnCodeThrew>(answer(QuicConnectionEnd.Crashed(thrown))).cause)
    }

    private class Refused(
        override val why: DatagramRefusal,
    ) : Exception(),
        SocketOpenRefused

    /** The words a TCP listener and a UDP socket have for the same refusal, so that an app handles a port in use once. */
    @Test
    fun aSocketThatWasNotOpenedIsSaidAsTcpAndUdpSayIt() {
        val at = BindTo.anyAddress(Port(443))
        val rows =
            listOf(
                Triple(Address.InUse, NotBound.PortTaken.AddressInUse::class, NotOpened.NothingLeft.NoLocalPort::class),
                Triple(Address.Unavailable, NotBound.NoSuchAddress.AddressNotLocal::class, NotOpened.NothingLeft.NoLocalPort::class),
                Triple(Address.NotPermitted, NotBound.NotAllowed.SystemForbids::class, NotOpened.NotAllowed.SystemForbids::class),
                Triple(
                    DatagramRefusal.LinkRefusal.Broken.OutOfMemory,
                    NotBound.NothingLeft.OutOfMemory::class,
                    NotOpened.NothingLeft.OutOfMemory::class,
                ),
            )
        for ((refusal, bound, dialled) in rows) {
            val fault = QuicSocketFault.OpenRefused(Refused(refusal))
            assertEquals(bound, fault.notBound(at)::class, "$refusal")
            assertEquals(dialled, why(QuicConnectionEnd.Network.SocketFailed(fault))::class, "$refusal")
        }
        val odd = QuicSocketFault.OpenRefused(Refused(DatagramRefusal.LinkRefusal.Broken.Unnamed))
        assertIs<NotBound.NotKnown.SystemSaid>(odd.notBound(at))
        assertIs<NotOpened.NotKnown.SystemSaid>(why(QuicConnectionEnd.Network.SocketFailed(odd)))
    }

    @Test
    fun aPeerTransportCloseWithAnInternalErrorIsTheHandshakeClosedByThePeerNotARefusal() {
        val closed = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.InternalError, reason = "no identity")
        assertEquals(NotOpened.TurnedAway.HandshakeClosedByPeer(dialed, 0x1L, "no identity"), why(closed))
    }

    @Test
    fun everyNonCryptoPeerTransportCodeCarriesItsCodeAndReason() {
        val errors: List<QuicTransportError> =
            listOf(
                QuicError.NoError,
                QuicError.InternalError,
                QuicError.ConnectionRefused,
                QuicError.FlowControlError,
                QuicError.ProtocolViolation,
                QuicError.TransportParameterError,
                QuicError.UnknownTransport(0x4242),
            )
        for (error in errors) {
            val leaf = why(QuicConnectionEnd.Closed.ByPeer.Protocol(error, reason = "why"))
            assertEquals(NotOpened.TurnedAway.HandshakeClosedByPeer(dialed, error.code, "why"), leaf, "$error")
            assertNotEquals<NotOpened>(NotOpened.TurnedAway.PortClosed(dialed), leaf, "$error is not ECONNREFUSED")
        }
    }

    @Test
    fun aPeerApplicationCloseCarriesItsCodeAndReason() {
        val closed = QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(0x10c), "going away")
        assertEquals(NotOpened.TurnedAway.HandshakeClosedByPeerApplication(dialed, 0x10cL, "going away"), why(closed))
    }

    @Test
    fun aPeerAlertOfNoApplicationProtocolIsNoCommonProtocol() {
        val closed = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.CryptoError(120))
        assertEquals(NoCommonProtocol(offered), answer(closed))
    }

    @Test
    fun anotherPeerAlertIsTheRefusalOfThePeerNamingTheAlert() {
        val leaf = why(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.CryptoError(40)))
        assertEquals(TlsFault.RefusedByPeer(TlsAlert(40), TlsIoPhase.Handshake), assertIs<NotOpened.TurnedAway.RefusedByPeer>(leaf).fault)
    }

    @Test
    fun aLocalCloseOverATransportErrorIsNotATlsFailure() {
        val leaf = why(QuicConnectionEnd.Closed.ByUs.App(QuicError.TransportParameterError))
        assertIs<NotOpened.NotKnown.SystemSaid>(leaf)
    }

    @Test
    fun aLocalCloseOverANonCertificateAlertSaysWhatTheTableSays() {
        // protocol_version fails the same way on every try: the stack's own failure, never retried as a transient one.
        val leaf = why(QuicConnectionEnd.Closed.ByUs.App(QuicError.CryptoError(70)))
        assertIs<TlsFault.Platform>(assertIs<NotOpened.NotSecure.HandshakeFailed>(leaf).fault)
        assertEquals<Retry>(Retry.NotAsIs, leaf.kind.retry)
    }

    /** The wait QUIC measured is handed on: a handshake that timed out says how long it waited, and an idle end has no number of ours. */
    @Test
    fun aHandshakeThatTimedOutSaysHowLongItWaited() {
        val waited =
            QuicHandshakeProgress(
                kotlin.time.Duration.parse("7s"),
                QuicRttSample.None,
                kotlin.time.Duration.ZERO,
                progress.link,
                0,
                progress.reached,
            )
        val silent = assertIs<NotOpened.NoAnswer.Silent>(why(QuicConnectionEnd.TimedOut.Handshake(waited)))
        assertEquals(Waited.Of(kotlin.time.Duration.parse("7s")), silent.waited)
        assertEquals(SilentPhase.Handshake, silent.phase)
        assertEquals(
            Waited.AsLongAsTheSystemDoes,
            assertIs<NotOpened.NoAnswer.Silent>(why(QuicConnectionEnd.TimedOut.Idle(com.ditchoom.io.LocalStall.Unsupported))).waited,
        )
    }

    @Test
    fun aStatelessResetIsAPeerThatForgotTheHandshake() {
        assertEquals(NotOpened.TurnedAway.Reset(dialed), why(QuicConnectionEnd.Network.Unexplained))
    }

    /** A system has one word for a device without a network and for one address that no network leads to: the device's own word decides. */
    @Test
    fun aDialThatHadNoWayIsOfflineOnlyWhereTheDeviceSaysSo() {
        val noWay =
            listOf(
                QuicConnectionEnd.Network.Gone.NoPathLeft,
                QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.NoWayBack),
                QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.IdleTime),
                QuicConnectionEnd.Network.Gone.NoNetwork,
                QuicConnectionEnd.Refused.BySystem.NothingSent(progress, QuicSendRefusal.NetworkUnreachable),
                QuicConnectionEnd.Refused.BySystem.NothingSent(progress, QuicSendRefusal.HostUnreachable),
            )

        fun kind(
            end: QuicConnectionEnd,
            network: DeviceNetwork,
        ) = end.dialFailure(offered, dialed, network).kind
        for (end in noWay) {
            assertEquals(true, end.hadNoWay, "$end")
            assertEquals<FailureKind>(FailureKind.offline, kind(end, DeviceNetwork.None), "$end")
            assertEquals<FailureKind>(FailureKind.noConnection, kind(end, DeviceNetwork.Some), "$end")
        }
        val port = QuicConnectionEnd.Refused.BySystem.NothingSent(progress, QuicSendRefusal.PortUnreachable)
        for (end in listOf(port, QuicConnectionEnd.Network.Unexplained, QuicConnectionEnd.TimedOut.Handshake(progress))) {
            assertEquals(false, end.hadNoWay, "$end")
            for (network in DeviceNetwork.entries) assertEquals(answer(end), end.dialFailure(offered, dialed, network), "$end")
        }
    }

    /** Offline is what this device says of itself: a way that is gone while it has a network is not. */
    @Test
    fun onlyALostNetworkIsNoNetwork() {
        assertEquals(NotOpened.NoNetwork.NetworkUnreachable(dialed), why(QuicConnectionEnd.Network.Gone.NoNetwork))
        for (end in listOf(
            QuicConnectionEnd.Network.Gone.NoPathLeft,
            QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.NoWayBack),
            QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.IdleTime),
        )) {
            assertEquals(NotOpened.NoAnswer.HostUnreachable(dialed), why(end), "$end")
        }
    }

    /** A firewall that refuses the datagrams is something a person changes, as it is where TCP is refused. */
    @Test
    fun datagramsThatThisSystemRefusesNeedTheUser() {
        val leaf = why(QuicConnectionEnd.Refused.BySystem.NothingSent(progress, QuicSendRefusal.PermissionDenied))
        assertEquals(NotOpened.NotAllowed.SystemForbids(dialed, NetworkAccess.SystemPolicy), leaf)
        assertEquals<FailureKind>(FailureKind.needsUser(UserAction.ChangeSystemPolicy), leaf.kind)
    }

    /** The loop's owner stopped it: nothing went wrong that anybody must hear of. */
    @Test
    fun aStoppedLoopIsNoFault() {
        assertEquals<FailureKind>(FailureKind.stopped, answer(QuicConnectionEnd.Closed.ByUs.LoopStopped).kind)
    }

    @Test
    fun refusedIsOnlyAnIcmpPortUnreachable() {
        assertEquals(
            NotOpened.TurnedAway.PortClosed(dialed),
            why(QuicConnectionEnd.Refused.BySystem.NothingSent(progress, QuicSendRefusal.PortUnreachable)),
        )
    }

    private val progress =
        QuicHandshakeProgress(
            kotlin.time.Duration.ZERO,
            QuicRttSample.None,
            kotlin.time.Duration.ZERO,
            LinkClass.Unknown,
            0,
            QuicHandshakeReached.NothingReceived,
        )
}
