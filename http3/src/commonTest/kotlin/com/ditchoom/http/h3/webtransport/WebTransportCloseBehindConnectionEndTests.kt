package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.utf8
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration

/**
 * A peer closes its session and then the connection. Whoever reads the CONNECT stream has the close in hand while a call on another stream
 * already sees the connection's end: that call answers the session's close, with its code and reason, and never the connection's end.
 */
class WebTransportCloseBehindConnectionEndTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val connectionEnd = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)
    private val closed = SessionOver.peerClosed(7u, "over").end

    private suspend fun TestScope.sessionOn(connection: FakeQuicConnection): OpenSession {
        val session = open((testSessions(connection).admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
        session.control.await()
        return session
    }

    /** [call] meets the connection's end before the session has its close, and is to answer the close. */
    private suspend fun TestScope.answersTheClose(
        session: OpenSession,
        call: suspend () -> Failure,
    ) {
        val answer = async { call() }
        runCurrent()
        assertFalse(answer.isCompleted, "answered before the session's end was known")
        session.connect.send(dataFrame(closeCapsule(7, utf8("over"))))
        assertTells(closed, answer.await())
    }

    private suspend fun TestScope.onAStream(call: suspend (SessionStream) -> Failure) {
        val peer = ConnectStreamPeer()
        val stream = FakeStream(4, peer)
        val session = sessionOn(FakeQuicConnection(bidi = ArrayDeque(listOf(stream))))
        val opened = session.core.openedBidi()
        peer.connectionGone(connectionEnd)
        stream.send.refuseWith = Gone.ConnectionEnded(connectionEnd)
        stream.send.finishRefusal = Gone.ConnectionEnded(connectionEnd)
        answersTheClose(session) { call(opened) }
    }

    @Test
    fun aRead() = recordedTest { onAStream { it.receive.read { skip() }.failure() } }

    @Test
    fun aReadWithADeadline() = recordedTest { onAStream { it.receive.read(Deadline.Within(Duration.ZERO)) { skip() }.failure() } }

    @Test
    fun aWrite() = recordedTest { onAStream { it.send.write { writeByte(1) }.failure() } }

    @Test
    fun aFinish() =
        recordedTest {
            onAStream {
                it.send.closeWrite().failure()
            }
        }

    private suspend fun TestScope.onAnOpen(open: suspend (WebTransportSessionStreams) -> Outcome<*, StreamNotOpened>) {
        val connection = FakeQuicConnection(opens = FakeQuicConnection.Opens.Ended(connectionEnd))
        // The open waits for the peer's credit, as one does whose peer allows no stream beside those it has.
        connection.limitBidiStreamsTo(0)
        val session = sessionOn(connection)
        answersTheClose(session) { assertIs<StreamNotOpened.ConnectionEnded>(open(session.core.streams).failure()).end }
    }

    @Test
    fun anOpen() = recordedTest { onAnOpen { it.openBidi(Deadline.UntilClosed) } }

    @Test
    fun anOpenOfASendingStream() = recordedTest { onAnOpen { it.openUni(Deadline.UntilClosed) } }
}
