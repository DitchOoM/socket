package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Layer 1: a connection's session table, its limit (draft-17 §5.1), and capsules a client sends before the 2xx (§3.2). */
class WebTransportSessionTableTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val config = TransportConfig.Default.leaked()

    private fun connectStream(
        id: Long,
        peer: ConnectStreamPeer,
    ) = H3Stream.both(FakeStream(id, peer), FixtureBuffers, config)

    private fun pool() = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)

    @Test
    fun aConnectOverTheOneSessionLimitIsResetWithRequestRejectedAndTheTableFreesOnceTheSessionEnds() =
        recordedTest {
            val table = testSessions()
            val firstPeer = ConnectStreamPeer()
            val first = assertIs<SessionAdmit.Admitted>(table.admitConnect(connectStream(0, firstPeer))).session
            val excess = ConnectStreamPeer()

            assertSame(SessionAdmit.OverLimit, table.admitConnect(connectStream(4, excess)))
            val rejected = Http3ErrorCode.REQUEST_REJECTED
            assertEquals(listOf(EndpointDid.Reset(rejected), EndpointDid.Stopped(rejected)), excess.did)
            assertSame(first, assertIs<SessionLookup.Found>(table.find(QuicStreamId(0))).session)
            assertSame(SessionLookup.NotFound, table.find(QuicStreamId(4)))

            val stream = FakeStream(0, firstPeer)
            val run = async { first.run(RawStream.Both(stream.send, stream.receive), pool(), config) { it.awaitEnd() } }
            firstPeer.fin()
            run.await()

            assertEquals(SessionLookup.Gone(SessionLeft.Ended), table.find(QuicStreamId(0)))
            assertIs<SessionAdmit.Admitted>(table.admitConnect(connectStream(8, ConnectStreamPeer())))
        }

    @Test
    fun aConnectAfterTheConnectionSaidGoodbyeIsResetWithRequestRejectedAndTheSessionsInTheTableAreAskedToDrain() =
        recordedTest {
            val table = testSessions(limit = WebTransportSessionLimit(2u))
            val first = assertIs<SessionAdmit.Admitted>(table.admit(QuicStreamId(0))).session
            table.drainAll()
            assertEquals(true, first.drainAsked.isCompleted, "the session in the table was asked to wind down")

            val late = ConnectStreamPeer()
            assertSame(SessionAdmit.GoingAway, table.admitConnect(connectStream(4, late)))
            val rejected = Http3ErrorCode.REQUEST_REJECTED
            assertEquals(
                listOf(EndpointDid.Reset(rejected), EndpointDid.Stopped(rejected)),
                late.did,
                "no application saw it: it may go elsewhere",
            )
            assertSame(SessionLookup.NotFound, table.find(QuicStreamId(4)))
        }

    @Test
    fun aSessionThatHasEndedNoLongerCountsAgainstTheLimitWhileItsOwnerIsStillWritingTheClose() =
        recordedTest {
            val table = testSessions()
            val first = assertIs<SessionAdmit.Admitted>(table.admit(QuicStreamId(0))).session

            // The peer's close was seen; the owner has not yet written the reply, so it has not left the table itself.
            first.settle(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))

            assertEquals(SessionLookup.Gone(SessionLeft.Ended), table.find(QuicStreamId(0)))
            assertIs<SessionAdmit.Admitted>(table.admitConnect(connectStream(4, ConnectStreamPeer())))
        }

    @Test
    fun capsulesSentBeforeTheAnswerAreHeldUnreadAndProcessedOnceTheSessionRuns() =
        recordedTest {
            val table = testSessions()
            val session = assertIs<SessionAdmit.Admitted>(table.admit(QuicStreamId(0))).session
            val peer = ConnectStreamPeer()
            peer.send(dataFrame(drainCapsule))
            advanceUntilIdle()

            assertEquals(SessionState.Pending, session.state())
            assertEquals(0, peer.reads)

            val stream = FakeStream(0, peer)
            val run = async { session.run(RawStream.Both(stream.send, stream.receive), pool(), config) { it.awaitEnd() } }
            assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), session.awaitDrain())
            peer.fin()
            assertIs<WebTransportSessionEnd.ByPeer>(run.await())
        }

    @Test
    fun capsulesSentBeforeARefusalAreDiscardedUnreadAndTheSessionNeverWas() =
        recordedTest {
            val table = testSessions()
            val peer = ConnectStreamPeer()
            val connect = connectStream(0, peer)
            val session = assertIs<SessionAdmit.Admitted>(table.admitConnect(connect)).session
            // Malformed: read, it would end a session as a violation. Unread, it is nothing.
            peer.send(dataFrame(capsule(0x2843, listOf(0))))

            session.notEstablished(connect)

            assertEquals(SessionState.NotEstablished, session.state())
            assertEquals(0, peer.reads)
            assertEquals(listOf(EndpointDid.Finished, EndpointDid.Stopped(Http3ErrorCode.NO_ERROR)), peer.did)
            assertEquals(0, table.size)
        }

    @Test
    fun aGoawayWhileTheSessionIsPendingDrainsItOnceItOpens() =
        recordedTest {
            val table = testSessions()
            val session = assertIs<SessionAdmit.Admitted>(table.admit(QuicStreamId(0))).session
            session.connectionGoingAway()
            assertEquals(SessionState.Pending, session.state())

            val peer = ConnectStreamPeer()
            val stream = FakeStream(0, peer)
            val run = async { session.run(RawStream.Both(stream.send, stream.receive), pool(), config) { it.awaitEnd() } }
            advanceUntilIdle()
            assertEquals(SessionState.Draining(DrainBy.PeerConnection), session.state())
            peer.fin()
            run.await()
        }
}
