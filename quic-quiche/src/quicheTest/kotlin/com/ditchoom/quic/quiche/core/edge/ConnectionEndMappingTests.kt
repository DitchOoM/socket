package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QuicAccessDenial
import com.ditchoom.quic.QuicAccessRemedy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeReached
import com.ditchoom.quic.QuicLoss
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicRttSample
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.HandshakeProgress
import com.ditchoom.quic.quiche.core.life.HandshakeReached
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val idleEnd = ConnEnd.IdleTimeout(LocalStall.Unsupported)

class ConnectionEndMappingTests {
    private val boom = IllegalStateException("boom")

    private val progress =
        HandshakeProgress(
            waited = 900.milliseconds,
            firstSample = RttSample.Sampled(12.milliseconds),
            prior = 333.milliseconds,
            link = LinkClass.Wifi,
            probes = 3,
            reached = HandshakeReached.PeerAnswered,
        )

    /** One of every [ConnEnd]; [variant] numbers them, and a variant missing here fails [everyEndIsCovered]. */
    private val samples: List<ConnEnd> =
        listOf(
            ConnEnd.ByPeerTransport(QuicError.ProtocolViolation),
            ConnEnd.ByLocal(QuicError.ApplicationError(7)),
            idleEnd,
            ConnEnd.HandshakeTimedOut(progress),
            ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(boom))),
            ConnEnd.ProcessingFailed(Thrown(boom)),
            ConnEnd.CallerFailed(Thrown(boom)),
            ConnEnd.LoopFailed(LoopEnd.PassFailed(boom)),
            ConnEnd.LoopStopped,
            ConnEnd.ServerClosed,
            ConnEnd.ServerClosedUnsettled,
            ConnEnd.NoErrorRecorded,
            ConnEnd.Released,
            ConnEnd.NetworkLost,
            ConnEnd.LocalAddressGone,
            ConnEnd.NoUsablePath,
            ConnEnd.HandshakeSendRefused(progress, SendRefusal.PermissionDenied),
            ConnEnd.AccessDenied(QuicAccessDenial.AndroidPermissionNotHeld),
            ConnEnd.EarlyDataRejected(QuicEarlyDataRejection.DeclinedByPeer, QuicEarlyDataChange.UnidirectionalStreams(4, 1, 2)),
            ConnEnd.ServerCertificateRefused(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier("not our key"))),
            ConnEnd.ByPeerApplication(QuicAppErrorCode(7)),
            ConnEnd.NeverSent(10.seconds, QuicPreSendHold.SetupQueued(9.seconds)),
            ConnEnd.NoWayBack,
        )

    /** Exhaustive without `else`: a new [ConnEnd] does not compile until it is numbered here and sampled above. */
    private fun variant(end: ConnEnd): Int =
        when (end) {
            is ConnEnd.ByPeerTransport -> 0
            is ConnEnd.ByPeerApplication -> 20
            is ConnEnd.NeverSent -> 21
            is ConnEnd.ByLocal -> 1
            is ConnEnd.IdleTimeout -> 2
            is ConnEnd.HandshakeTimedOut -> 3
            is ConnEnd.SocketFailed -> 4
            is ConnEnd.ProcessingFailed -> 5
            is ConnEnd.CallerFailed -> 6
            is ConnEnd.LoopFailed -> 7
            is ConnEnd.LoopStopped -> 8
            is ConnEnd.ServerClosed -> 9
            is ConnEnd.ServerClosedUnsettled -> 10
            is ConnEnd.NoErrorRecorded -> 11
            is ConnEnd.Released -> 12
            is ConnEnd.NetworkLost -> 13
            is ConnEnd.LocalAddressGone -> 14
            is ConnEnd.NoWayBack -> 22
            is ConnEnd.NoUsablePath -> 15
            is ConnEnd.HandshakeSendRefused -> 16
            is ConnEnd.AccessDenied -> 17
            is ConnEnd.EarlyDataRejected -> 18
            is ConnEnd.ServerCertificateRefused -> 19
        }

    /** The public variant each end must map to, numbered as [variant] numbers ends. */
    private fun publicVariant(end: QuicConnectionEnd): Int =
        when (end) {
            // The checked server's refusal of our certificate is the peer's transport close, told by its meaning.
            is QuicConnectionEnd.ByASide.ByPeerTransport, is QuicConnectionEnd.Refused.ClientCertificate -> 0
            is QuicConnectionEnd.ByASide.ByPeerApplication -> 20
            is QuicConnectionEnd.Lifecycle.NeverSent -> 21
            is QuicConnectionEnd.ByASide.ByLocal -> 1
            is QuicConnectionEnd.TimedOut.Idle -> 2
            is QuicConnectionEnd.TimedOut.Handshake -> 3
            is QuicConnectionEnd.Network.SocketFailed -> 4
            is QuicConnectionEnd.OurFailure.Processing -> 5
            is QuicConnectionEnd.OurFailure.Caller -> 6
            is QuicConnectionEnd.OurFailure.Loop -> 7
            is QuicConnectionEnd.OurFailure.LoopStopped -> 8
            is QuicConnectionEnd.Lifecycle.ServerClosed -> 9
            is QuicConnectionEnd.Lifecycle.ServerClosedUnsettled -> 10
            is QuicConnectionEnd.Network.NoErrorRecorded -> 11
            is QuicConnectionEnd.Lifecycle.Released -> 12
            is QuicConnectionEnd.Network.Lost -> 13
            is QuicConnectionEnd.Network.LocalAddressGone -> 14
            is QuicConnectionEnd.Network.NoWayBack -> 22
            is QuicConnectionEnd.Network.NoUsablePath -> 15
            is QuicConnectionEnd.Refused.HandshakeSend -> 16
            is QuicConnectionEnd.Refused.AccessDenied -> 17
            is QuicConnectionEnd.Refused.EarlyData -> 18
            is QuicConnectionEnd.Refused.ServerCertificate -> 19
        }

    @Test
    fun everyEndIsCovered() {
        assertEquals((0 until samples.size).toList(), samples.map(::variant))
    }

    @Test
    fun eachEndMapsToExactlyOnePublicEnd() {
        for (end in samples) {
            val public = publicEndOf(end)
            assertEquals(variant(end), publicVariant(public), "$end mapped to $public")
        }
    }

    @Test
    fun theCloseExceptionCarriesThePublicEndAndAReasonDerivedFromIt() {
        for (end in samples) {
            val thrown = assertIs<QuicCloseException>(endedWith(end, QuicCloseCircumstance.Ended))
            assertEquals(variant(end), publicVariant(thrown.end))
            assertEquals(thrown.end.quicError, thrown.quicError)
            assertEquals(publicEndOf(end).quicError, thrown.quicError)
        }
    }

    @Test
    fun aDenialCrossesWholeAndTheCloseNamesTheAccessAndItsRemedy() {
        val thrown =
            assertIs<QuicCloseException>(
                endedWith(ConnEnd.AccessDenied(QuicAccessDenial.MacosNoRouteOnLink), QuicCloseCircumstance.HandshakeFailed),
            )
        assertSame(QuicAccessDenial.MacosNoRouteOnLink, assertIs<QuicConnectionEnd.Refused.AccessDenied>(thrown.end).denial)
        assertEquals(QuicError.NoError, thrown.quicError, "no CONNECTION_CLOSE was exchanged and nothing timed out")
        val message = thrown.message.orEmpty()
        assertTrue(NetworkAccess.LocalNetwork.description in message, message)
        assertEquals(QuicAccessRemedy.AllowLocalNetworkInMacosSettings, QuicAccessDenial.MacosNoRouteOnLink.remedy)
        assertTrue("Local Network" in message, message)
    }

    @Test
    fun theFieldsThatExplainAnEndCrossToThePublicType() {
        val timedOut = assertIs<QuicConnectionEnd.TimedOut.Handshake>(publicEndOf(ConnEnd.HandshakeTimedOut(progress)))
        assertEquals(900.milliseconds, timedOut.progress.waited)
        assertEquals(QuicRttSample.Sampled(12.milliseconds), timedOut.progress.firstSample)
        assertEquals(333.milliseconds, timedOut.progress.prior)
        assertEquals(LinkClass.Wifi, timedOut.progress.link)
        assertEquals(3, timedOut.progress.probes)
        assertEquals(QuicHandshakeReached.PeerAnswered, timedOut.progress.reached)

        val refused =
            assertIs<QuicConnectionEnd.Refused.HandshakeSend>(
                publicEndOf(ConnEnd.HandshakeSendRefused(progress, SendRefusal.HostUnreachable)),
            )
        assertEquals(QuicHandshakeReached.PeerAnswered, refused.progress.reached)
        assertEquals(QuicSendRefusal.HostUnreachable, refused.refusal)
        assertSame(
            boom,
            assertIs<QuicSendRefusal.Unnamed>(
                assertIs<QuicConnectionEnd.Refused.HandshakeSend>(
                    publicEndOf(ConnEnd.HandshakeSendRefused(progress, SendRefusal.Unnamed(Thrown(boom)))),
                ).refusal,
            ).thrown,
        )

        val socket =
            assertIs<QuicConnectionEnd.Network.SocketFailed>(publicEndOf(ConnEnd.SocketFailed(SocketFault.Unnamed(Thrown(boom)))))
        assertSame(boom, assertIs<QuicSocketFault.Unnamed>(socket.fault).thrown)
        assertIs<QuicSocketFault.Closed>(
            assertIs<QuicConnectionEnd.Network.SocketFailed>(publicEndOf(ConnEnd.SocketFailed(SocketFault.Closed))).fault,
        )

        val loop = assertIs<QuicConnectionEnd.OurFailure.Loop>(publicEndOf(ConnEnd.LoopFailed(LoopEnd.PassFailed(boom))))
        assertSame(boom, loop.thrown)
        assertSame(boom, (endedWith(ConnEnd.LoopFailed(LoopEnd.PassFailed(boom)), QuicCloseCircumstance.Ended)).cause)
    }

    @Test
    fun aConnectThatNeverSentIsNotAHandshakeTimeoutAndItsCloseNamesWhatHeldIt() {
        val held = QuicPreSendHold.InSetup(queued = 7.seconds)
        val end = ConnEnd.NeverSent(10.seconds, held)
        assertEquals(QuicConnectionEnd.Lifecycle.NeverSent(10.seconds, held), publicEndOf(end))
        assertEquals(QuicError.NeverSent(10.seconds, held), publicEndOf(end).quicError)
        val message = endedWith(end, QuicCloseCircumstance.HandshakeFailed).message.orEmpty()
        assertTrue("NeverSent(waited=10s, held=InSetup(queued=7s))" in message, message)
        assertTrue("HandshakeTimeout" !in message, message)
    }

    @Test
    fun theReasonsCallersAlreadyMatchOnAreUnchanged() {
        assertEquals(QuicError.IdleTimeout, publicEndOf(idleEnd).quicError)
        assertEquals(
            QuicError.HandshakeTimeout(900.milliseconds),
            publicEndOf(ConnEnd.HandshakeTimedOut(progress)).quicError,
        )
        assertEquals(QuicError.NoError, publicEndOf(ConnEnd.ServerClosed).quicError)
        assertEquals(QuicError.NoViablePath, publicEndOf(ConnEnd.NoUsablePath).quicError)
        assertEquals(QuicError.NoError, publicEndOf(ConnEnd.NetworkLost).quicError)
    }

    /** Nothing came for the idle time: what a call reads is one kind, whatever the platform had said of the network. */
    @Test
    fun everyIdleEndIsOneKindOfLoss() {
        for (end in listOf(idleEnd, ConnEnd.NetworkLost, ConnEnd.LocalAddressGone)) {
            assertEquals(LossKind.IdleTimeout, assertIs<End.Lost>(publicEndOf(end).asEnd()).why, "$end")
        }
        assertEquals(QuicLoss.NoUsablePath, assertIs<End.Lost>(publicEndOf(ConnEnd.NoUsablePath).asEnd()).why)
    }

    /** The way back from a lost second socket was refused at once: no idle time passed, so the end is not an idle timeout, and a type tells it apart. */
    @Test
    fun aWayBackRefusedAtOnceIsNotAnIdleTimeout() {
        val end = publicEndOf(ConnEnd.NoWayBack)
        assertSame(QuicConnectionEnd.Network.NoWayBack, end)
        assertEquals(QuicLoss.LocalAddressGone, assertIs<End.Lost>(end.asEnd()).why)
        assertNotEquals(LossKind.IdleTimeout, assertIs<End.Lost>(end.asEnd()).why)
    }

    @Test
    fun aPeersTransportCloseKeepsItsFrameTypeAndItsReason() {
        val close = ConnEnd.ByPeerTransport(QuicError.ProtocolViolation, QuicCloseFrameType.Named(0x06), "crypto")
        assertEquals(
            QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.ProtocolViolation, QuicCloseFrameType.Named(0x06), "crypto"),
            publicEndOf(close),
        )
        assertEquals(QuicError.ProtocolViolation, publicEndOf(close).quicError)
    }

    @Test
    fun aPeersApplicationCloseKeepsItsCodeAndItsReasonAndBlamesNoFrame() {
        val close = ConnEnd.ByPeerApplication(QuicAppErrorCode(0xBEEF), "bye")
        assertEquals(QuicConnectionEnd.ByASide.ByPeerApplication(QuicAppErrorCode(0xBEEF), "bye"), publicEndOf(close))
        assertEquals(QuicError.ApplicationError(0xBEEF), publicEndOf(close).quicError)
    }
}
