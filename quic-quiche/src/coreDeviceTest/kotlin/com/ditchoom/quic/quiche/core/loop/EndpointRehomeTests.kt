package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.edge.CloseWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.TEST_NETWORK
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Reopened
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.transport.trace.TraceEvent
import com.ditchoom.transport.trace.TraceSink
import java.net.BindException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A socket whose network changed under it is reopened on the loop, and its connection sends from the new socket in
 * the same pass instead of waiting out a backed-off timer. Over a scripted quiche, a fake socket and virtual time.
 */
class EndpointRehomeTests {
    private val ms = 1_000_000L

    @Test
    fun aRehomedSocketIsReopenedAndTheConnectionSendsFromItInThatPassAndRecordsIt() {
        // A PTO backed off to eight seconds: quiche sends nothing until then on its own.
        val api = StubQuicheApi().apply { connTimeout = 8.seconds }
        val io = FakeIo()
        var sent = 0
        io.onSend = { pending ->
            sent += pending
            SendBatchResult.AllTaken
        }
        val recorded = ArrayList<TraceEvent>()
        val rig =
            ConnRig(api, io = io, capture = TraceCapture.On(QuicTraceRecorder(TraceSink { recorded += it }, Clocks.System.marks.markNow())))
        rig.pass(0)
        api.onProbeNow = { api.connSendQueue.addLast(60) }

        rig.rehome()
        rig.pass(10 * ms)

        assertEquals(1, io.reopens, "the socket was reopened")
        assertEquals(1, sent, "the datagram left the new socket in the pass that reopened it, not eight seconds later")
        assertEquals(emptyList(), rig.sink.ended)
        assertTrue(recorded.any { it is TraceEvent.PathState && it.phase == "Rehomed" }, "the flight recording shows it: $recorded")
    }

    /**
     * The report that asked for the reopen is a hint: a reopen the platform refuses leaves the old socket carrying. The
     * connection probes it in the same pass (the datagram leaves from the old socket) and says why in its flight.
     */
    @Test
    fun aReopenThatIsRefusedKeepsTheOldSocketAndProbesItAtOnce() {
        val api = StubQuicheApi().apply { connTimeout = 8.seconds }
        val io = FakeIo()
        io.reopenAnswer = Reopened.Kept(Thrown(BindException("Address already in use")))
        var sent = 0
        io.onSend = { pending ->
            sent += pending
            SendBatchResult.AllTaken
        }
        val recorded = ArrayList<TraceEvent>()
        val rig =
            ConnRig(api, io = io, capture = TraceCapture.On(QuicTraceRecorder(TraceSink { recorded += it }, Clocks.System.marks.markNow())))
        rig.pass(0)
        api.onProbeNow = { api.connSendQueue.addLast(60) }

        rig.rehome()
        rig.pass(10 * ms)

        assertEquals(1, io.reopens, "the reopen was asked")
        assertEquals(0, io.closes, "the old socket was closed")
        assertEquals(emptyList(), rig.sink.ended, "a refused reopen ended the connection")
        assertEquals(1, sent, "the probe did not leave from the old socket in the pass that kept it")
        assertTrue(recorded.any { it is TraceEvent.PathState && it.phase == "ReopenKept" }, "the flight does not say why: $recorded")
    }

    /** Data keeps flowing on the old socket after a refused reopen, and the socket is read again. */
    @Test
    fun theKeptSocketKeepsCarryingAfterARefusedReopen() {
        val io = FakeIo()
        io.reopenAnswer = Reopened.Kept(Thrown(BindException("Address already in use")))
        var sent = 0
        io.onSend = { pending ->
            sent += pending
            SendBatchResult.AllTaken
        }
        val api = StubQuicheApi()
        val rig = ConnRig(api, io = io)
        rig.pass(0)
        rig.rehome()
        rig.pass(1 * ms)
        val readsBefore = io.receives

        api.connSendQueue.addLast(60)
        rig.endpoint.readable(Via.Carrying)
        rig.pass(2 * ms)

        assertTrue(io.receives > readsBefore, "the kept socket was not read again")
        assertEquals(1, sent, "nothing left on the kept socket")
        assertEquals(emptyList(), rig.sink.ended)
    }

    /** A kept socket that then fails for good ends the connection by that failure, not by the refused reopen. */
    @Test
    fun aKeptSocketThatThenFailsForGoodEndsTheConnectionAsASocketFailure() {
        val io = FakeIo()
        io.reopenAnswer = Reopened.Kept(Thrown(BindException("Address already in use")))
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)
        rig.rehome()
        rig.pass(1 * ms)
        assertEquals(emptyList(), rig.sink.ended, "precondition: the refused reopen ended nothing")

        io.receiveThrows = java.io.IOException("socket gone")
        rig.endpoint.readable(Via.Carrying)
        rig.pass(2 * ms)

        val end = assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single())
        assertTrue(end.fault !is SocketFault.ReopenRefused, "the failure was named as the refused reopen: ${end.fault}")
    }

    /** A socket that is closed already cannot carry on: the reopen's refusal is its failure, and says why. */
    @Test
    fun aSocketThatCannotBeReopenedBecauseItIsClosedEndsItsConnectionWithWhy() {
        val io = FakeIo()
        val refusal = BindException("Address already in use")
        io.reopenAnswer = Reopened.Refused(Thrown(refusal))
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)

        rig.rehome()
        rig.pass(1 * ms)

        val fault = assertIs<SocketFault.ReopenRefused>(assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single()).fault)
        assertEquals(refusal, fault.thrown.throwable)
    }

    /** A connection past its close point has its socket reopened by no rehome: quiche holds its close on the socket it has. */
    @Test
    fun aRehomeAfterTheCloseReopensNothing() {
        val io = FakeIo()
        io.reopenAnswer = Reopened.Refused(Thrown(BindException("Address already in use")))
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(1 * ms)
        assertIs<Life.Closing>(rig.conn.life(), "precondition: the connection is closing")

        rig.rehome()
        rig.pass(2 * ms)

        assertEquals(0, io.reopens, "the socket of a closed connection was reopened")
    }

    /** A promotion the loop runs after the connection's close point publishes nothing: nothing reads where it went. */
    @Test
    fun aPromotionAfterTheCloseIsNotPublished() {
        val io = FakeIo().apply { besideAnswer = Beside.Opened(PathKey(4, 0, 0L, 0x7F000002L)) }
        val rig = ConnRig(StubQuicheApi(), io = io)
        rig.pass(0)
        val second = SocketTicket.FIRST.next()
        rig.loop.move(rig.endpoint, second, PathKey(4, 0, 0L, 0L), RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1 * ms)
        rig.conn.submit(CloseWork(QuicError.NoError))
        rig.pass(2 * ms)
        assertIs<Life.Closing>(rig.conn.life(), "precondition: the connection is closing")

        rig.loop.promote(rig.endpoint, second)
        rig.pass(3 * ms)

        assertEquals(SocketTicket.FIRST, rig.carried.read().ticket, "a promotion past the close point was published")
    }
}
