package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.outstanding
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.http.h3.varint
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Layer 1, draft-17 §6: every way the peer, or the connection, ends a session, as its value and what went on the wire. */
class WebTransportSessionPeerEndTests {
    private val gone = WebTransportWire.WT_SESSION_GONE

    private fun close(
        code: UInt,
        reason: String,
    ) = (WebTransportClose.of(code, reason) as WebTransportCloseOf.Made).close

    @Test
    fun aPeersCloseCapsuleEndsTheSessionByPeerWithItsCodeAndReasonAndThisSideFinishes() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(7, utf8("bye ✓"))))
            val end = running.end.await()

            assertEquals(WebTransportSessionEnd.ByPeer(close(7u, "bye ✓")), end)
            assertEquals(SessionState.Ended(end), running.session.state())
            assertEquals(listOf(EndpointDid.Finished, EndpointDid.Stopped(gone)), running.peer.did)
            assertEquals(0, running.table.size)
            assertEquals(0, running.pool.outstanding())
        }

    @Test
    fun aCloseCapsuleSplitAcrossReadsAndFramesIsJoinedBeforeItIsRead() =
        recordedTest {
            val running = runSession()
            val capsule = closeCapsule(0x1234_5678, utf8("split"))
            running.peer.send(dataFrame(capsule.take(3)).take(2))
            running.peer.send(dataFrame(capsule.take(3)).drop(2))
            running.peer.send(dataFrame(capsule.drop(3)))

            assertEquals(WebTransportSessionEnd.ByPeer(close(0x1234_5678u, "split")), running.end.await())
        }

    @Test
    fun aPeersFinWithNoCapsuleIsACleanCloseByPeer() =
        recordedTest {
            val running = runSession()
            running.peer.fin()

            assertEquals(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean), running.end.await())
            assertEquals(EndpointDid.Finished, running.peer.did.first())
        }

    @Test
    fun aPeersResetOfTheConnectStreamAbortsTheSessionWithItsCodeAndThisSideResetsWithSessionGone() =
        recordedTest {
            val running = runSession()
            running.peer.reset()

            val end = running.end.await()
            assertEquals(WebTransportSessionEnd.AbortedByPeer(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED)), end)
            assertEquals(listOf(EndpointDid.Reset(gone), EndpointDid.Stopped(gone)), running.peer.did)
        }

    @Test
    fun aPeersStopSendingSeenOnAControlWriteAbortsTheSessionWithItsCode() =
        recordedTest {
            val running = runSession()
            running.stream.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(0x99))
            assertEquals(WebTransportDrainAsk.Asked, running.control.await().drain())

            assertEquals(WebTransportSessionEnd.AbortedByPeer(QuicAppErrorCode(0x99)), running.end.await())
        }

    @Test
    fun aControlWriteRefusedForAnotherCallsWriteAbortsTheSessionAsOurOwnFailure() =
        recordedTest {
            val running = runSession()
            running.stream.send.refuseWith = NotNow.SenderBusy
            assertEquals(WebTransportDrainAsk.Asked, running.control.await().drain())

            assertEquals(WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.ControlStreamBusy), running.end.await())
            val internal = Http3ErrorCode.INTERNAL_ERROR
            assertEquals(listOf(EndpointDid.Reset(internal), EndpointDid.Stopped(internal)), running.peer.did)
        }

    @Test
    fun theConnectionEndingUnderTheSessionEndsItWithTheConnectionsEndAndSendsNothing() =
        recordedTest {
            val running = runSession()
            val connectionEnd = QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError)
            running.peer.connectionGone(connectionEnd)

            assertEquals(WebTransportSessionEnd.ConnectionEnded(connectionEnd), running.end.await())
            assertEquals(emptyList(), running.peer.did)
            assertEquals(0, running.table.size)
        }

    @Test
    fun aPeersDrainCapsuleDrainsTheSessionWhichStaysUsable() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(drainCapsule))
            val control = running.control.await()

            assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), control.awaitDrain())
            assertEquals(SessionState.Draining(DrainBy.PeerSession), control.state())
            running.peer.send(dataFrame(closeCapsule(1)))
            assertEquals(WebTransportSessionEnd.ByPeer(close(1u, "")), running.end.await())
        }

    @Test
    fun aGoawayDrainsTheSessionAsTheConnections() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            running.session.connectionGoingAway()

            assertEquals(WebTransportDrain.Asked(DrainBy.PeerConnection), control.awaitDrain())
            assertEquals(SessionState.Draining(DrainBy.PeerConnection), control.state())
            running.peer.fin()
            running.end.await()
        }

    @Test
    fun flowControlAndUnknownCapsulesAndUnknownFramesAreSkippedByLengthAsTheyArrive() =
        recordedTest {
            val running = runSession()
            val maxData = capsule(WebTransportWire.WT_MAX_DATA, varint(1_000_000))
            val unknown = capsule(0x29, List(5000) { it and 0x7F })
            val greaseFrame = varint(0x21) + varint(3) + listOf(1, 2, 3)
            val capsules = maxData + unknown + drainCapsule
            running.peer.send(dataFrame(capsules.take(100)) + greaseFrame)
            running.peer.send(dataFrame(capsules.drop(100)))

            assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), running.control.await().awaitDrain())
            running.peer.fin()
            assertIs<WebTransportSessionEnd.ByPeer>(running.end.await())
            assertEquals(0, running.pool.outstanding())
        }
}
