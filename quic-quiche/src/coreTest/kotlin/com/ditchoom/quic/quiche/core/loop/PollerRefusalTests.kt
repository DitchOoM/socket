package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.LaneSent
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.Neighbour
import com.ditchoom.quic.quiche.core.testing.RecordingSink
import com.ditchoom.quic.quiche.core.testing.TEST_NETWORK
import com.ditchoom.quic.quiche.core.testing.batchWith
import com.ditchoom.quic.quiche.core.testing.testIoFailure
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The system refuses to watch one socket (out of memory, its limit of watches, a descriptor closed from outside): that is that socket's
 * failure. A second one's move ends, a carrying one is lost with its own connection at most, and the loop serves the others on.
 */
class PollerRefusalTests {
    private val poller = FakePoller()
    private val io = FakeIo().apply { besideAnswer = Beside.Opened(LOCAL) }

    /** The connection whose socket is refused, polled as token 0, and another on its loop, as token 1: two adds. */
    private val rig = ConnRig(io = io, poller = poller, lanes = CallerLanes.Of(FixedPool(1) { CallerSend(it, batchWith(1, lane = 1)) }))
    private val other = Neighbour(rig)

    private fun passes(at: LongRange) {
        for (now in at) rig.pass(now * MILLI)
    }

    private fun opensASecond(ticket: SocketTicket) = rig.loop.move(rig.endpoint, ticket, BIND, RttPrior.CONFIGURED, TEST_NETWORK)

    private fun RecordingSink.endedWithItsSocket() = assertIs<ConnEnd.SocketFailed>(ended.single(), "$ended")

    private fun othersGoOn() = assertEquals(emptyList(), other.sink.ended, "a neighbour ended with the refused socket")

    @Test
    fun aFirstSocketThatIsRefusedEndsItsOwnConnection() {
        poller.refusedAdds += 3
        val third = Neighbour(rig)
        passes(0L..20L)
        third.sink.endedWithItsSocket()
        assertEquals(emptyList(), rig.sink.ended)
        othersGoOn()
    }

    @Test
    fun aSecondSocketThatIsRefusedAsItOpensEndsItsMoveAndGivesItsSlotBack() {
        passes(0L..0L)
        poller.refusedAdds += 3
        opensASecond(ASKED)
        passes(1L..3L)
        refusedAndTheNextOneOpens()
    }

    @Test
    fun aSecondSocketThatIsRefusedOnceItIsMadeEndsItsMoveAndGivesItsSlotBack() {
        io.besideAnswer = Beside.Arriving
        io.settleAnswer = Beside.Arriving
        passes(0L..0L)
        poller.refusedAdds += 3
        opensASecond(ASKED)
        passes(1L..1L)
        io.settleAnswer = Beside.Opened(LOCAL)
        passes(2L..4L)
        io.besideAnswer = Beside.Opened(LOCAL)
        refusedAndTheNextOneOpens()
    }

    private fun refusedAndTheNextOneOpens() {
        assertEquals(3, poller.adds, "precondition: the second socket was handed to the poller")
        assertEquals(1, io.secondsClosed, "the refused socket is closed")
        opensASecond(ASKED.next())
        passes(5L..6L)
        assertEquals(setOf(0, 1, 2), poller.watched, "the next one takes the slot the refused one gave back")
        assertEquals(emptyList(), rig.sink.ended)
        othersGoOn()
    }

    @Test
    fun aSecondSocketThatIsRefusedAsItTakesOverIsTheCarryingSocketsFailure() {
        passes(0L..0L)
        opensASecond(ASKED)
        passes(1L..1L)
        poller.refusedAdds += 4
        rig.loop.promote(rig.endpoint, ASKED)
        passes(2L..20L)
        assertEquals(1, io.promotes, "precondition")
        rig.sink.endedWithItsSocket()
        othersGoOn()
    }

    @Test
    fun aLeftSocketThatIsRefusedIsReadEmptyAndClosed() {
        passes(0L..0L)
        opensASecond(ASKED)
        passes(1L..1L)
        poller.refusedAdds += 5
        rig.loop.promote(rig.endpoint, ASKED)
        passes(2L..4L)
        assertEquals(5, poller.adds, "precondition: the left socket was handed to the poller")
        assertEquals(1, io.secondsClosed, "the left socket nobody watches stays open")
        assertEquals(1, io.leftReceives, "what the left socket held was not read before its close")
        assertEquals(setOf(0, 1), poller.watched)
        assertEquals(emptyList(), rig.sink.ended)
        othersGoOn()
    }

    @Test
    fun aSocketThatCannotBeWatchedForRoomEndsItsOwnConnection() {
        passes(0L..0L)
        poller.refusedInterests += 0
        io.onSend = { SendBatchResult.Partial(0, UdpError.WouldBlock) }
        val lane = assertIs<CallerSend>(rig.socket.takeLane())
        assertEquals(LaneSent.Deferred, rig.socket.sendInPlace(lane, rig.loop.flight.ring, rig.clock.at))
        passes(1L..20L)
        rig.sink.endedWithItsSocket()
        othersGoOn()
    }

    @Test
    fun aRestingSocketThatIsRefusedAsItComesBackEndsItsOwnConnection() {
        io.receiveAnswer = ReceiveBatchResult.Failed(UdpError.Unnamed(Thrown(testIoFailure("no name"))))
        passes(0L..1L)
        assertEquals(setOf(1), poller.watched, "precondition: the socket rests")
        poller.refusedAdds += 3
        passes(2L..40L)
        assertEquals(3, poller.adds, "precondition: the rest is over")
        rig.sink.endedWithItsSocket()
        othersGoOn()
    }

    private companion object {
        const val MILLI = 1_000_000L
        val ASKED = SocketTicket.FIRST.next()
        val BIND = PathKey(4, 0, 0L, 0L)
        val LOCAL = PathKey(4, 50_001, 0L, 0x7F000001L)
    }
}
