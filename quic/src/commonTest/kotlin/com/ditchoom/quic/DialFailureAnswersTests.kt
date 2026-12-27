@file:OptIn(InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.retry
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/**
 * What a dial's last end is answered as. [TransportFailure.Connect.Refused] is the network's answer, ECONNREFUSED or an ICMP
 * port-unreachable: a peer that answered the handshake with a CONNECTION_CLOSE is never reported as refused or unreachable.
 */
class DialFailureAnswersTests {
    private val dialed = Dialed.Target(Dial("example.test", 443))
    private val offered = listOf(ApplicationProtocol("h3"))

    private fun answer(end: QuicConnectionEnd) = end.dialFailure(offered, dialed)

    private fun why(end: QuicConnectionEnd): TransportFailure = assertIs<Unreachable>(answer(end)).why

    @Test
    fun aPeerTransportCloseWithAnInternalErrorIsTheHandshakeClosedByThePeerNotARefusal() {
        val closed = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.InternalError, reason = "no identity")
        assertEquals(TransportFailure.Connect.HandshakeClosedByPeer(dialed, 0x1L, "no identity"), why(closed))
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
            val leaf = why(QuicConnectionEnd.ByASide.ByPeerTransport(error, reason = "why"))
            assertEquals(TransportFailure.Connect.HandshakeClosedByPeer(dialed, error.code, "why"), leaf, "$error")
            assertNotEquals(TransportFailure.Connect.Refused(dialed), leaf, "$error is not ECONNREFUSED")
        }
    }

    @Test
    fun aPeerApplicationCloseCarriesItsCodeAndReason() {
        val closed = QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(0x10c), "going away")
        assertEquals(TransportFailure.Connect.HandshakeClosedByPeerApplication(dialed, 0x10cL, "going away"), why(closed))
    }

    @Test
    fun aPeerAlertOfNoApplicationProtocolIsNoCommonProtocol() {
        val closed = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.CryptoError(120))
        assertEquals(NoCommonProtocol(offered), answer(closed))
    }

    @Test
    fun anotherPeerAlertIsTheRefusalOfThePeerNamingTheAlert() {
        val leaf = why(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.CryptoError(40)))
        assertEquals(TlsFault.RefusedByPeer(TlsAlert(40), TlsIoPhase.Handshake), leaf)
    }

    @Test
    fun aLocalCloseOverATransportErrorIsNotATlsFailure() {
        val leaf = why(QuicConnectionEnd.ByASide.ByLocal(QuicError.TransportParameterError))
        assertIs<TransportFailure.Connect.Unclassified>(leaf)
    }

    @Test
    fun aLocalCloseOverANonCertificateAlertSaysWhatTheTableSays() {
        // protocol_version fails the same way on every try: the stack's own failure, never retried as a transient one.
        val leaf = why(QuicConnectionEnd.ByASide.ByLocal(QuicError.CryptoError(70)))
        assertIs<TlsFault.Platform>(leaf)
        assertEquals<Retry>(Retry.NotAsIs, leaf.kind.retry)
    }

    @Test
    fun aStatelessResetIsAPeerThatForgotTheHandshake() {
        assertEquals(TransportFailure.Connect.ResetWhileConnecting(dialed), why(QuicConnectionEnd.Network.NoErrorRecorded))
    }

    /** A system has one word for a device without a network and for one address that no network leads to: the device's own word decides. */
    @Test
    fun aDialThatHadNoWayIsOfflineOnlyWhereTheDeviceSaysSo() {
        val noWay =
            listOf(
                QuicConnectionEnd.Network.NoUsablePath,
                QuicConnectionEnd.Network.NoWayBack,
                QuicConnectionEnd.Network.LocalAddressGone,
                QuicConnectionEnd.Network.Lost,
                QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.NetworkUnreachable),
                QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.HostUnreachable),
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
        val port = QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.PortUnreachable)
        for (end in listOf(port, QuicConnectionEnd.Network.NoErrorRecorded, QuicConnectionEnd.TimedOut.Handshake(progress))) {
            assertEquals(false, end.hadNoWay, "$end")
            for (network in DeviceNetwork.entries) assertEquals(answer(end), end.dialFailure(offered, dialed, network), "$end")
        }
    }

    /** Offline is what this device says of itself: a way that is gone while it has a network is not. */
    @Test
    fun onlyALostNetworkIsNoNetwork() {
        assertEquals(TransportFailure.Connect.NetworkUnreachable(dialed), why(QuicConnectionEnd.Network.Lost))
        for (end in listOf(
            QuicConnectionEnd.Network.NoUsablePath,
            QuicConnectionEnd.Network.NoWayBack,
            QuicConnectionEnd.Network.LocalAddressGone,
        )) {
            assertEquals(TransportFailure.Connect.HostUnreachable(dialed), why(end), "$end")
        }
    }

    /** A firewall that refuses the datagrams is something a person changes, as it is where TCP is refused. */
    @Test
    fun datagramsThatThisSystemRefusesNeedTheUser() {
        val leaf = why(QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.PermissionDenied))
        assertEquals(TransportFailure.Connect.AccessDenied(dialed, NetworkAccess.SystemPolicy), leaf)
        assertEquals<FailureKind>(FailureKind.needsUser(UserAction.ChangeSystemPolicy), leaf.kind)
    }

    /** The loop's owner stopped it: nothing went wrong that anybody must hear of. */
    @Test
    fun aStoppedLoopIsNoFault() {
        assertEquals<FailureKind>(FailureKind.stopped, answer(QuicConnectionEnd.OurFailure.LoopStopped).kind)
    }

    @Test
    fun refusedIsOnlyAnIcmpPortUnreachable() {
        assertEquals(
            TransportFailure.Connect.Refused(dialed),
            why(QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.PortUnreachable)),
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
