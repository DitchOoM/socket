@file:OptIn(InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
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
    fun anotherPeerAlertIsATlsHandshakeFailureNamingTheAlert() {
        val leaf = why(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.CryptoError(40)))
        assertEquals(TlsFault.HandshakeFailed(PlatformDetail.Text("the peer closed the handshake with TLS alert 40")), leaf)
    }

    @Test
    fun aLocalCloseOverATransportErrorIsNotATlsFailure() {
        val leaf = why(QuicConnectionEnd.ByASide.ByLocal(QuicError.TransportParameterError))
        assertIs<TransportFailure.Connect.Unclassified>(leaf)
    }

    @Test
    fun aLocalCloseOverANonCertificateAlertIsATlsHandshakeFailure() {
        val leaf = why(QuicConnectionEnd.ByASide.ByLocal(QuicError.CryptoError(70)))
        assertEquals(TlsFault.HandshakeFailed(PlatformDetail.Text("this side closed the handshake with TLS alert 70")), leaf)
    }

    @Test
    fun noErrorRecordedIsNotANetworkRoute() {
        assertIs<TransportFailure.Connect.Unclassified>(why(QuicConnectionEnd.Network.NoErrorRecorded))
        assertEquals(TransportFailure.Connect.NetworkUnreachable(dialed), why(QuicConnectionEnd.Network.NoUsablePath))
    }

    @Test
    fun refusedIsOnlyAnIcmpPortUnreachable() {
        val progress =
            QuicHandshakeProgress(
                kotlin.time.Duration.ZERO,
                QuicRttSample.None,
                kotlin.time.Duration.ZERO,
                LinkClass.Unknown,
                0,
                QuicHandshakeReached.NothingReceived,
            )
        assertEquals(
            TransportFailure.Connect.Refused(dialed),
            why(QuicConnectionEnd.Refused.HandshakeSend(progress, QuicSendRefusal.PortUnreachable)),
        )
    }
}
