package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.LaneTake
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.TEST_NETWORK
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.testConn
import com.ditchoom.quic.quiche.core.testing.unreadCarried
import com.ditchoom.quic.quiche.core.testing.unwatchedRest
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlinx.coroutines.Runnable
import java.io.IOException
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What one socket's io failing reaches: a second socket's failure ends at most its move, a carrying socket's failure
 * ends at most its own connection, and a socket that cannot carry any more is still closed and its lanes shut.
 */
class CarriageFailureTests {
    @Test
    fun aSecondSocketsReadThatThrowsEndsOnlyItsMove() {
        val io = FakeIo().apply { besideAnswer = Beside.Opened(LOCAL) }
        val rig = ConnRig(io = io)
        rig.pass(0)
        rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1)
        io.secondReceiveThrows = IOException("second socket gone")
        rig.endpoint.readable(Via.Probing)
        for (at in 2L..6L) rig.pass(at)
        assertEquals(emptyList(), rig.sink.ended, "a second socket's read that threw ended the connection")
        assertEquals(1, io.secondsClosed, "the second socket that threw was not closed")
    }

    /** The pause was the failing socket's: the one that carries in its place is read at once. */
    @Test
    fun aSocketThatTakesOverFromARestingOneIsReadAtOnce() {
        val io = FakeIo().apply { besideAnswer = Beside.Opened(LOCAL) }
        val rig = ConnRig(io = io)
        io.receiveAnswer = ReceiveBatchResult.Failed(UdpError.Unnamed(Thrown(IOException("no name"))))
        rig.pass(0)
        rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1)
        val before = io.receives
        rig.pass(2)
        assertEquals(before, io.receives, "the carrying socket rests")
        io.receiveAnswer = ReceiveBatchResult.Nothing
        rig.loop.promote(rig.endpoint, ASKED)
        rig.pass(3)
        rig.endpoint.readable(Via.Carrying)
        rig.pass(4)
        assertEquals(before + 1, io.receives, "the socket that took over is read")
    }

    @Test
    fun aSecondSocketBeingMadeThatThrowsEndsOnlyItsMove() {
        val io =
            FakeIo().apply {
                besideAnswer = Beside.Arriving
                settleAnswer = Beside.Arriving
            }
        val rig = ConnRig(io = io)
        rig.pass(0)
        rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1)
        io.settleThrows = IOException("second socket could not be made")
        for (at in 2L..6L) rig.pass(at)
        assertEquals(emptyList(), rig.sink.ended, "a second socket that threw while being made ended the connection")
        assertEquals(1, io.secondsClosed, "the second socket that threw while being made was not closed")
    }

    /** The close of the second socket throws as the carrying one dies: that connection ends, and its loop serves on. */
    @Test
    fun aCloseThatThrowsAsTheCarryingSocketDiesEndsOnlyItsConnection() {
        val io = FakeIo().apply { besideAnswer = Beside.Opened(LOCAL) }
        val rig = ConnRig(io = io)
        val other = Neighbour(rig)
        rig.pass(0)
        rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1)
        io.closeSecondThrows = IOException("second socket's close failed")
        io.receiveThrows = IOException("carrying socket gone")
        rig.endpoint.readable(Via.Carrying)
        for (at in 2L..20L) rig.pass(at)
        assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single(), "the failing endpoint's connection: ${rig.sink.ended}")
        assertEquals(emptyList(), other.sink.ended, "a neighbour on the loop ended with the failing socket")
        assertTrue(other.conn.life() !is Life.Ended, "the loop stopped serving the neighbour")
    }

    @Test
    fun aCarryingSocketFoundClosedByARehomeEndsTheConnectionClosesTheSocketAndShutsItsLanes() {
        val io = FakeIo().apply { probeAnswer = SocketProbe.Closed }
        val rig = ConnRig(io = io, lanes = lanes())
        rig.pass(0)
        rig.rehome()
        for (at in 1L..20L) rig.pass(at)
        assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single())
        assertEquals(1, io.closes, "the io of a socket that a rehome found closed was not closed")
        assertIs<LaneTake.None>(rig.socket.takeLane(), "the socket that a rehome found closed still lends lanes")
    }

    /** A dead socket stays while a lane is out: it is read, opened beside and sent on by nobody, and then leaves clean. */
    @Test
    fun aDeadSocketHoldingALaneReadsOpensAndSendsNothingThenLeavesClean() {
        val poller = TokenCountingPoller()
        val io = FakeIo().apply { besideAnswer = Beside.Opened(LOCAL) }
        val rig = ConnRig(io = io, poller = poller, lanes = lanes())
        rig.pass(0)
        rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
        rig.pass(1)
        val lane = assertIs<CallerSend>(rig.socket.takeLane(), "precondition: a lane is lent")
        io.receiveThrows = IOException("carrying socket gone")
        rig.endpoint.readable(Via.Carrying)
        rig.pass(2)
        assertIs<ConnEnd.SocketFailed>(rig.sink.ended.single(), "precondition: the carrying socket died")
        io.receiveThrows = null
        val reads = io.receives + io.secondReceives
        val sends = io.sendCalls
        for (at in 3L..10L) {
            rig.loop.move(rig.endpoint, ASKED.next(), BIND, RttPrior.CONFIGURED, TEST_NETWORK)
            rig.endpoint.readable(Via.Carrying)
            rig.endpoint.readable(Via.Probing)
            rig.pass(at * 1_000_000L)
        }
        assertEquals(reads, io.receives + io.secondReceives, "a dead socket was read")
        assertEquals(listOf(ASKED), io.openedAs, "a socket was opened beside a dead one")
        assertEquals(sends, io.sendCalls, "a dead socket was sent on")
        assertEquals(0, io.closes, "precondition: the socket waits for its lane")
        rig.socket.returnLane(lane)
        for (at in 11L..30L) rig.pass(at * 1_000_000L)
        assertEquals(1, io.closes, "the dead socket was not closed once its lane came back")
        for (token in poller.added.toSet()) {
            assertEquals(
                poller.added.count { it == token },
                poller.removed.count { it == token },
                "token $token: ${poller.added} ${poller.removed}",
            )
        }
    }

    /** A second client connection on [rig]'s loop. */
    private class Neighbour(
        rig: ConnRig,
    ) {
        val sink = RecordingSink()
        private val io = FakeIo()
        private val socket =
            SendPort(io, rig.loop.port, CallerLanes.None, RecordingWork(), rig.loop.counts, rig.loop.callerCounts)
        val conn =
            testConn(
                StubQuicheApi(),
                CoreTestRules,
                SendTarget.ConnectedPeer,
                TraceCapture.Off,
                rig.loop,
                socket,
                rig.clock,
                sink,
                ConnCounts(),
            )

        init {
            val endpoint =
                Endpoint(
                    SocketRefs(SocketRef(DatagramChannel.open()), SocketRef(DatagramChannel.open())),
                    io,
                    socket,
                    Route.Fixed(
                        conn,
                        OwnBatch(SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500))),
                        unreadCarried(),
                        unwatchedRest(rig.loop),
                    ),
                    Runnable { },
                )
            rig.loop.attach(endpoint)
            conn.start()
        }
    }

    private companion object {
        val ASKED = SocketTicket.FIRST.next()
        val BIND = PathKey(4, 0, 0L, 0L)
        val LOCAL = PathKey(4, 50_001, 0L, 0x7F000001L)

        fun lanes() = CallerLanes.Of(FixedPool(1) { CallerSend(it, SendBatch(nativeBytes(8 * 1500), BatchLimits(8, 1500), lane = 1)) })
    }
}
