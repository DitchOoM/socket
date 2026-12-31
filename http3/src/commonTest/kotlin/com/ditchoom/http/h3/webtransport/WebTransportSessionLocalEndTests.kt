package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Layer 1, draft-17 §6: every way this side ends a session, and drain, as values and what went on the wire. */
class WebTransportSessionLocalEndTests {
    private val gone = WebTransportWire.WT_SESSION_GONE

    /** The limit of a close, which none of these comes near. */
    private val within = 10.seconds

    @Test
    fun aLocalCloseSendsTheCloseCapsuleWithTheFinInOneWriteAndEndsTheSessionByLocal() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()

            val end = control.close(42u, "done", within).end
            assertTells(End.WeClosed(RawCode(42)), end)
            assertSame(end, running.end.await().end, "one end, told once")
            assertEquals(
                listOf(EndpointDid.Wrote(dataFrame(closeCapsule(42, utf8("done"))), fin = true), EndpointDid.Stopped(gone)),
                running.peer.did,
            )
            assertEquals(0, running.table.size)
            assertEquals(0, running.counted.outstanding())
        }

    /** The connection of a session goes with it, so the session leaves it only once its close is on the wire: the peer would hear a cut else. */
    @Test
    fun aClosedSessionNeedsItsConnectionUntilItsCloseIsOnTheWire() =
        recordedTest {
            val session = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val peer = ConnectStreamPeer()
            val connect = FakeStream(0, peer)
            val room = CompletableDeferred<Unit>()
            connect.send.writeGate = room
            backgroundScope.launch {
                session.run(RawStream.Both(connect.send, connect.receive), session.table.link.pool, TransportConfig.Default.leaked()) {
                    session.awaitEnd()
                }
            }
            runCurrent()
            val left = async { session.awaitLeft() }
            val closing = async { session.close(42u, "done", within).end }
            runCurrent()
            assertEquals(true, session.streams.allRead.isCompleted, "the session has ended and holds nothing to read")
            assertEquals(emptyList(), peer.did, "its close waits for room")
            assertEquals(false, left.isCompleted, "the connection may not go yet")
            room.complete(Unit)
            left.await()
            assertEquals(EndpointDid.Wrote(dataFrame(closeCapsule(42, utf8("done"))), fin = true), peer.did.first())
            closing.await()
        }

    @Test
    fun aBlockThatReturnsClosesTheSessionCleanlyWithACapsuleAndFin() =
        recordedTest {
            val running = runSession { }

            assertTells(SessionOver.WeClosedClean, running.end.await())
            assertEquals(EndpointDid.Wrote(dataFrame(closeCapsule(0)), fin = true), running.peer.did.first())
        }

    @Test
    fun aBlockThatThrowsAbortsTheSessionWithWhatItThrewAndResetsWithInternalError() =
        recordedTest {
            val thrown = IllegalStateException("the application failed")
            val running = runSession { throw thrown }

            assertSame(thrown, assertIs<End.Threw>(running.end.await().end).cause)
            val internal = Http3ErrorCode.INTERNAL_ERROR
            assertEquals(listOf(EndpointDid.Reset(internal), EndpointDid.Stopped(internal)), running.peer.did)
        }

    @Test
    fun aCancelledSessionAbortsAsCancelledAndResetsWithRequestCancelled() =
        recordedTest {
            val running = runSession { awaitCancellation() }
            running.control.await()
            running.end.cancel()
            assertFailsWith<CancellationException> { running.end.await() }

            val code = Http3ErrorCode.REQUEST_CANCELLED
            assertTells(SessionState.Ended(SessionOver.cancelled(code)), running.session.state())
            assertEquals(listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)), running.peer.did)
            assertEquals(0, running.table.size)
        }

    @Test
    fun aSecondCloseAnswersTheFirstsEndAndSendsNothingMore() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()

            val first = control.close(1u, "first", within).end
            assertTells(End.WeClosed(RawCode(1)), first)
            assertSame(first, control.close(2u, "second", within).end)
            running.end.await()
            assertEquals(1, running.peer.did.count { it is EndpointDid.Wrote })
        }

    @Test
    fun drainSendsOneDrainCapsuleKeepsTheSessionUsableAndASecondAskSendsNothing() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()

            repeat(2) { assertEquals(Outcome.Ok, control.askDrain()) }
            assertSame(SessionState.Draining, control.state())
            assertEquals(Outcome.Ok, control.awaitDrain())
            advanceUntilIdle()
            assertEquals<List<EndpointDid>>(listOf(EndpointDid.Wrote(dataFrame(drainCapsule), fin = false)), running.peer.did)

            control.close(0u, "", within).let { }
            assertEquals(2, running.peer.did.count { it is EndpointDid.Wrote })
        }

    @Test
    fun aSecondAskIsAnsweredAsTheFirstWhenThePeersEndOvertookIt() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            assertEquals(Outcome.Ok, control.askDrain())
            // The forced interleaving behind the alpha06 dry-run red: the peer answers the first ask with its end before the second ask.
            running.peer.fin()
            val end = running.end.await()

            assertEquals(Outcome.Ok, control.askDrain())
            assertTells(PeerClosedClean, end)
        }

    @Test
    fun drainAfterTheEndAnswersTheEnd() =
        recordedTest {
            val running = runSession()
            val control = running.control.await()
            val end = control.close(0u, "", within).end

            assertSame<Any>(end, control.askDrain().failure())
            assertSame<Any>(end, control.awaitDrain().failure())
        }

    @Test
    fun aCloseAfterThePeerEndedAnswersThePeersEnd() =
        recordedTest {
            val running = runSession()
            running.peer.fin()
            val end = running.end.await()

            assertSame(
                end.end,
                running.control
                    .await()
                    .close(3u, "too late", within)
                    .end,
            )
        }

    @Test
    fun aCloseWhoseCapsuleQuicRefusesEndsTheSessionByLocal() =
        recordedTest {
            val running = runSession()
            val refusal = Gone.ConnectionEnded(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError))
            running.stream.send.refuseWith = refusal

            assertTells(
                SessionOver.WeClosedClean.end,
                running.control
                    .await()
                    .close(0u, "", within)
                    .end,
            )
            assertTells(SessionOver.WeClosedClean, running.end.await())
        }
}
