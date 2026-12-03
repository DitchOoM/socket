package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.SendTarget
import com.ditchoom.socket.quic.core.observe.CallerCounts
import com.ditchoom.socket.quic.core.observe.FlightRing
import com.ditchoom.socket.quic.core.observe.LoopCounts
import com.ditchoom.socket.quic.core.pool.FixedPool
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.quic.core.testing.FakePoller
import com.ditchoom.socket.quic.core.testing.Limits
import com.ditchoom.socket.quic.core.testing.RecordingWork
import com.ditchoom.socket.quic.core.testing.batchWith
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SendBatch
import com.ditchoom.socket.quic.core.udp.SendBatchResult
import com.ditchoom.socket.quic.core.udp.UdpError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A socket takes datagrams in the order they were written: a lane handed to the loop goes before anything sent after
 * it, the loop's batch and another caller's lane alike, whenever the socket regains room.
 */
class SendOrderTests {
    private val fake = FakeIo()

    /** Which batch each send that the socket took came from: 0 the loop's, a lane's its index plus one. */
    private val taken = ArrayList<Int>()
    private var room = Room.Open
    private val io =
        object : DatagramBatchIo by fake {
            override fun send(batch: SendBatch): SendBatchResult =
                when (room) {
                    Room.Full -> SendBatchResult.Partial(0, UdpError.WouldBlock)
                    Room.Dead -> SendBatchResult.Partial(0, UdpError.SocketClosed)
                    Room.Open -> SendBatchResult.AllTaken.also { taken.add(batch.lane) }
                }
        }
    private val port = LoopPort(FakePoller())
    private val lanes =
        CallerLanes.Of(
            FixedPool(2) { CallerSend(it, SendBatch(nativeBytes(Limits.maxDatagrams * Limits.maxDatagramSize), Limits, it + 1)) },
        )
    private val flight = FlightRing(64)
    private val now = Nanos(1L)
    private val socket = SendPort(io, port, lanes, RecordingWork(), LoopCounts(), CallerCounts())

    /** The loop's send of the lane is refused, then the socket has room again before the loop sends its own batch. */
    @Test
    fun theLoopsBatchLeavesBehindALaneTheSocketRefusedEvenOnceItHasRoom() {
        val lane = deferredLane()
        port.runWork()
        assertEquals(Flushed.Full, socket.flushWaiting(flight, now))
        room = Room.Open
        val batch = batchWith(2)
        assertEquals(Flushed.Sent, socket.flush(batch, flight, now))
        assertEquals(listOf(lane, 0), taken, "the lane's datagrams first, then the loop's")
        assertEquals(false, socket.hasWaiting(), "no lane waits")
    }

    /** The loop has not yet taken the lane its caller handed over: its batch waits rather than leave first. */
    @Test
    fun theLoopsBatchWaitsForALaneHandedOverButNotYetTaken() {
        val lane = deferredLane()
        room = Room.Open
        val batch = batchWith(2)
        assertEquals(Flushed.Full, socket.flush(batch, flight, now), "a lane on its way to the loop goes first")
        assertEquals(emptyList(), taken)
        assertEquals(2, batch.pending)
        port.runWork()
        assertEquals(Flushed.Sent, socket.flush(batch, flight, now))
        assertEquals(listOf(lane, 0), taken)
    }

    /** A second caller of the connection finds room the first one's lane did not: its datagrams go behind that lane. */
    @Test
    fun aSecondLaneGoesBehindTheFirstWhenTheSocketRegainsRoom() {
        val first = deferredLane()
        room = Room.Open
        val second = assertIs<CallerSend>(socket.takeLane())
        second.batch.commit(100, 0L, SendTarget.ConnectedPeer)
        assertEquals(LaneSent.Deferred, socket.sendInPlace(second, flight, now), "behind the waiting lane")
        assertEquals(emptyList(), taken)
        port.runWork()
        assertEquals(Flushed.Sent, socket.flushWaiting(flight, now))
        assertEquals(listOf(first, second.batch.lane), taken, "the lanes leave in the order they were handed over")
        assertEquals(false, socket.hasWaiting(), "no lane waits")
        assertEquals(2, lanes.pool.available())
    }

    /**
     * The socket dies under the oldest of two lanes the loop holds: both are dropped and back, so none is owed and the
     * socket's close does not wait on them.
     */
    @Test
    fun aSocketThatDiesUnderALaneDropsEveryLaneWaitingBehindIt() {
        deferredLane()
        room = Room.Open
        val second = assertIs<CallerSend>(socket.takeLane())
        second.batch.commit(100, 0L, SendTarget.ConnectedPeer)
        assertEquals(LaneSent.Deferred, socket.sendInPlace(second, flight, now), "behind the waiting lane")
        port.runWork()
        room = Room.Dead
        assertEquals(Flushed.Dead, socket.flushWaiting(flight, now))
        assertEquals(emptyList(), taken)
        assertEquals(false, socket.hasWaiting(), "no lane is owed once the socket died")
        assertEquals(2, lanes.pool.available(), "every lane is back")
    }

    /** A lane the loop takes after its socket died, which the loop no longer sends from: dropped and back. */
    @Test
    fun aLaneHandedOverAfterItsSocketDiedIsDroppedOnceTheLoopDropsWhatWaits() {
        deferredLane()
        socket.receiveFailed(UdpError.SocketClosed)
        port.runWork()
        socket.dropWaiting()
        assertEquals(emptyList(), taken)
        assertEquals(false, socket.hasWaiting(), "no lane is owed")
        assertEquals(2, lanes.pool.available(), "the lane is back")
    }

    /** A lane whose socket refused it for want of room, handed to the loop; its number. */
    private fun deferredLane(): Int {
        val lane = assertIs<CallerSend>(socket.takeLane())
        repeat(2) { lane.batch.commit(100, 0L, SendTarget.ConnectedPeer) }
        room = Room.Full
        assertEquals(LaneSent.Deferred, socket.sendInPlace(lane, flight, now))
        return lane.batch.lane
    }

    private enum class Room { Open, Full, Dead }
}
