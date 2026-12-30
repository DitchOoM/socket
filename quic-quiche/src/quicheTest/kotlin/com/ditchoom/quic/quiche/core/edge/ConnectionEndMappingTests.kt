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
import com.ditchoom.quic.QuicCloseNotice
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEndedAfter
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicHandshakeReached
import com.ditchoom.quic.QuicLoss
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.QuicRttSample
import com.ditchoom.quic.QuicSendRefusal
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.describe
import com.ditchoom.quic.quicError
import com.ditchoom.quic.quiche.core.conn.describe
import com.ditchoom.quic.quiche.core.life.CloseSender
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.HandshakeProgress
import com.ditchoom.quic.quiche.core.life.HandshakeReached
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.core.life.ServerProof
import com.ditchoom.quic.quiche.core.life.flightCode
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

    /**
     * The one place each end has for an app, with every field it carries, and what every transport's [End] says of it. Exhaustive without
     * `else`: a new [ConnEnd] does not compile until its place is written here.
     */
    private fun place(end: ConnEnd): Place =
        when (end) {
            is ConnEnd.ByPeerTransport ->
                Place(QuicConnectionEnd.Closed.ByPeer.Protocol(end.error, end.frame, end.reason), Said.PeerClosed)
            is ConnEnd.ByPeerApplication -> Place(QuicConnectionEnd.Closed.ByPeer.App(end.code, end.reason), Said.PeerClosed)
            is ConnEnd.ByLocal -> Place(QuicConnectionEnd.Closed.ByUs.App(end.error), Said.WeClosed)
            is ConnEnd.ServerClosed -> Place(QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.Sent), Said.WeClosed)
            is ConnEnd.ServerClosedUnsettled ->
                Place(QuicConnectionEnd.Closed.ByUs.ServerStopped(QuicCloseNotice.NotSent), Said.Lost(QuicLoss.ServerClosedUnsettled))
            is ConnEnd.LoopStopped -> Place(QuicConnectionEnd.Closed.ByUs.LoopStopped, Said.Lost(QuicLoss.LoopStopped))
            is ConnEnd.Released -> Place(QuicConnectionEnd.Closed.ByUs.Released, Said.WeClosed)
            is ConnEnd.IdleTimeout -> Place(QuicConnectionEnd.TimedOut.Idle(end.localStall), Said.Lost(LossKind.IdleTimeout))
            is ConnEnd.HandshakeTimedOut ->
                Place(QuicConnectionEnd.TimedOut.Handshake(publicProgressOf(end.progress)), Said.Lost(LossKind.HandshakeUnanswered))
            is ConnEnd.NeverSent -> Place(QuicConnectionEnd.TimedOut.NeverSent(end.waited, end.held), Said.Lost(QuicLoss.NeverSent))
            is ConnEnd.NetworkLost -> Place(QuicConnectionEnd.Network.Gone.NoNetwork, Said.Lost(LossKind.IdleTimeout))
            is ConnEnd.LocalAddressGone ->
                Place(QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.IdleTime), Said.Lost(LossKind.IdleTimeout))
            is ConnEnd.NoWayBack ->
                Place(QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.NoWayBack), Said.Lost(QuicLoss.LocalAddressGone))
            is ConnEnd.NoUsablePath -> Place(QuicConnectionEnd.Network.Gone.NoPathLeft, Said.Lost(QuicLoss.NoUsablePath))
            is ConnEnd.SocketFailed ->
                Place(QuicConnectionEnd.Network.SocketFailed(publicFaultOf(end.fault)), Said.Lost(QuicLoss.SocketFailed))
            is ConnEnd.NoErrorRecorded -> Place(QuicConnectionEnd.Network.Unexplained, Said.Lost(QuicLoss.NoErrorRecorded))
            is ConnEnd.ServerCertificateRefused ->
                Place(QuicConnectionEnd.Refused.Certificate.Theirs(end.refusal), Said.Lost(QuicLoss.ServerCertificateRefused))
            is ConnEnd.AccessDenied -> Place(QuicConnectionEnd.Refused.BySystem.NoPermission(end.denial), Said.Lost(QuicLoss.AccessDenied))
            is ConnEnd.HandshakeSendRefused ->
                Place(
                    QuicConnectionEnd.Refused.BySystem.NothingSent(publicProgressOf(end.progress), publicRefusalOf(end.refusal)),
                    Said.Lost(QuicLoss.HandshakeSendRefused),
                )
            is ConnEnd.EarlyDataRejected ->
                Place(QuicConnectionEnd.Refused.EarlyData(end.reason, end.change), Said.Lost(QuicLoss.EarlyDataRefused))
            is ConnEnd.ProcessingFailed -> Place(QuicConnectionEnd.Crashed(end.thrown.throwable), Said.Threw)
            is ConnEnd.CallerFailed -> Place(QuicConnectionEnd.Crashed(end.thrown.throwable), Said.Threw)
            is ConnEnd.LoopFailed -> Place(QuicConnectionEnd.Crashed(boom), Said.Threw)
        }

    private data class Place(
        val end: QuicConnectionEnd,
        val said: Said,
    )

    /** What [End] every transport has for it. */
    private sealed interface Said {
        data object PeerClosed : Said

        data object WeClosed : Said

        data object Threw : Said

        data class Lost(
            val why: LossKind,
        ) : Said
    }

    private fun said(end: End): Said =
        when (end) {
            is End.PeerClosed -> Said.PeerClosed
            is End.WeClosed -> Said.WeClosed
            is End.Threw -> Said.Threw
            is End.Lost -> Said.Lost(end.why)
            else -> throw AssertionError("no connection ends as $end")
        }

    @Test
    fun everyEndIsCovered() {
        assertEquals((0 until samples.size).toList(), samples.map(::variant))
    }

    @Test
    fun eachEndHasItsOnePlaceWithAllItCarries() {
        for (end in samples) {
            val public = publicEndOf(end)
            assertEquals(place(end), Place(public, said(public.asEnd())), "$end")
        }
        // Two ends share a place only where an app cannot use the difference: which thread threw.
        val shared = samples.groupBy { place(it).end }.values.filter { it.size > 1 }
        assertEquals(listOf(setOf(5, 6, 7)), shared.map { ends -> ends.map(::variant).toSet() })
    }

    /** The checked server's refusal of our certificate is its transport close, told by its meaning. */
    @Test
    fun aCheckedServersRefusalOfOurCertificateIsThatRefusal() {
        val server = ServerProof(ServerCheckedBy.Tls).also { it.handshakeCompleted() }
        val close =
            ConnEnd.ByPeerTransport(
                QuicError.CryptoError(116),
                reason = "no certificate",
                sent = CloseSender.TheHandshakesPeer(server),
            )
        val ours = assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(publicEndOf(close))
        assertEquals(116, ours.alert.number)
        assertEquals("no certificate", ours.reason)
    }

    /** Recordings on disk hold these numbers. */
    @Test
    fun theNumbersOfTheEndsInARecordingStay() {
        val numbers = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 15, 11, 12, 13, 14, 16, 17, 18, 19, 20, 1, 21, 22)
        assertEquals(numbers, samples.map { it.flightCode() })
    }

    /** Which thread threw is no word for an app, and a report still says it. */
    @Test
    fun aCrashSaysWhereInTheRecordingAndTheTrace() {
        val crashes =
            listOf(
                ConnEnd.ProcessingFailed(Thrown(boom)) to CrashSite.Processing,
                ConnEnd.CallerFailed(Thrown(boom)) to CrashSite.Caller,
                ConnEnd.LoopFailed(LoopEnd.PassFailed(boom)) to CrashSite.Loop,
            )
        for ((end, site) in crashes) {
            assertEquals(site, crashSiteOf(end))
            assertEquals("${publicEndOf(end).describe()}, in $site", end.describe())
        }
        assertEquals(CrashSite.None, crashSiteOf(ConnEnd.ServerClosed))
    }

    /** Nothing crashed, and nothing was opened: a connect that waits for the loop and a connection placed on it hear the same. */
    @Test
    fun aThreadTheSystemRefusedIsOneAnswerForTheConnectAndForAConnectionAlreadyPlaced() {
        val refused = LoopEnd.ThreadRefused(boom)
        val placed = ConnEnd.LoopFailed(refused)
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.SocketFailed(QuicSocketFault.OpenRefused(boom)), publicEndOf(placed))
        assertEquals(CoreLoopsClosed(refused).publicEnd(), publicEndOf(placed))
        assertEquals(CrashSite.None, crashSiteOf(placed))
        assertTrue(placed.describe().startsWith("network: SocketFailed("), placed.describe())
    }

    @Test
    fun theCloseExceptionCarriesThePublicEndAndAReasonDerivedFromIt() {
        for (end in samples) {
            val thrown = closeOf(end, QuicCloseCircumstance.Ended)
            assertEquals(publicEndOf(end), thrown.end)
            assertEquals(thrown.end.quicError, thrown.quicError)
        }
    }

    @Test
    fun aDenialCrossesWholeAndTheCloseNamesTheAccessAndItsRemedy() {
        val thrown =
            assertIs<QuicCloseException>(
                closeOf(ConnEnd.AccessDenied(QuicAccessDenial.MacosNoRouteOnLink), QuicCloseCircumstance.HandshakeFailed),
            )
        assertSame(QuicAccessDenial.MacosNoRouteOnLink, assertIs<QuicConnectionEnd.Refused.BySystem.NoPermission>(thrown.end).denial)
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
            assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(
                publicEndOf(ConnEnd.HandshakeSendRefused(progress, SendRefusal.HostUnreachable)),
            )
        assertEquals(QuicHandshakeReached.PeerAnswered, refused.progress.reached)
        assertEquals(QuicSendRefusal.HostUnreachable, refused.refusal)
        assertSame(
            boom,
            assertIs<QuicSendRefusal.Unnamed>(
                assertIs<QuicConnectionEnd.Refused.BySystem.NothingSent>(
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

        val loop = assertIs<QuicConnectionEnd.Crashed>(publicEndOf(ConnEnd.LoopFailed(LoopEnd.PassFailed(boom))))
        assertSame(boom, loop.cause)
        assertSame(boom, closeOf(ConnEnd.LoopFailed(LoopEnd.PassFailed(boom)), QuicCloseCircumstance.Ended).cause)
    }

    @Test
    fun aConnectThatNeverSentIsNotAHandshakeTimeoutAndItsCloseNamesWhatHeldIt() {
        val held = QuicPreSendHold.InSetup(queued = 7.seconds)
        val end = ConnEnd.NeverSent(10.seconds, held)
        assertEquals(QuicConnectionEnd.TimedOut.NeverSent(10.seconds, held), publicEndOf(end))
        val message = closeOf(end, QuicCloseCircumstance.HandshakeFailed).message.orEmpty()
        assertTrue("NeverSent(waited=10s, held=InSetup(queued=7s))" in message, message)
        assertTrue("HandshakeTimeout" !in message, message)
    }

    @Test
    fun theErrorCodeOfAnEndIsNamedOrNone() {
        assertEquals(QuicError.NoError, publicEndOf(idleEnd).quicError, "a timeout is no protocol error")
        assertEquals(QuicError.NoError, publicEndOf(ConnEnd.HandshakeTimedOut(progress)).quicError)
        assertEquals(QuicError.ProcessingFailed, publicEndOf(ConnEnd.CallerFailed(Thrown(boom))).quicError)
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
        assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Gone.AddressGone(QuicEndedAfter.NoWayBack), end)
        assertEquals(QuicLoss.LocalAddressGone, assertIs<End.Lost>(end.asEnd()).why)
        assertNotEquals(LossKind.IdleTimeout, assertIs<End.Lost>(end.asEnd()).why)
    }

    @Test
    fun aPeersTransportCloseKeepsItsFrameTypeAndItsReason() {
        val close = ConnEnd.ByPeerTransport(QuicError.ProtocolViolation, QuicCloseFrameType.Named(0x06), "crypto")
        assertEquals(
            QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.ProtocolViolation, QuicCloseFrameType.Named(0x06), "crypto"),
            publicEndOf(close),
        )
        assertEquals(QuicError.ProtocolViolation, publicEndOf(close).quicError)
    }

    @Test
    fun aPeersApplicationCloseKeepsItsCodeAndItsReasonAndBlamesNoFrame() {
        val close = ConnEnd.ByPeerApplication(QuicAppErrorCode(0xBEEF), "bye")
        assertEquals(QuicConnectionEnd.Closed.ByPeer.App(QuicAppErrorCode(0xBEEF), "bye"), publicEndOf(close))
        assertEquals(QuicError.ApplicationError(0xBEEF), publicEndOf(close).quicError)
    }
}
