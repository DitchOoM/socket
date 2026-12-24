package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.SleepPlan
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.observe.CallerCounts
import com.ditchoom.quic.quiche.core.observe.FlightKind
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.HandOffOutcome
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.Limits
import com.ditchoom.quic.quiche.core.testing.RecordingWork
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.batchWith
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** [SendPort] classifies every refusal the way design section 8.3 says, on every path, against a scripted io. */
class SendPortTests {
    private val io = FakeIo()
    private val port = loopPort(FakePoller())
    private val died = RecordingWork()
    private val loopCounts = LoopCounts()
    private val callerCounts = CallerCounts()
    private val lanes =
        CallerLanes.Of(
            FixedPool(2) {
                CallerSend(
                    it,
                    SendBatch(
                        nativeBytes(Limits.maxDatagrams * Limits.maxDatagramSize),
                        Limits,
                        it + 1,
                    ),
                )
            },
        )
    private val clock = VirtualClock()
    private val flight = FlightRing(64)
    private val socket = SendPort(io, port, lanes, died, loopCounts, callerCounts)
    private val unnamed = UdpError.Unnamed(Thrown(IllegalStateException()))

    private fun deadFault(): SocketFault = assertIs<SocketHealth.Dead>(socket.health()).fault

    @Test
    fun everythingTakenIsSent() {
        val batch = batchWith(3)
        assertEquals(Flushed.Sent, socket.flush(batch, flight, clock.at))
        assertEquals(0, batch.pending)
        assertEquals(3L, loopCounts.datagramsOut)
        assertIs<SocketHealth.Live>(socket.health())
    }

    @Test
    fun aFullSocketKeepsTheRestAndAsksForWritability() {
        val batch = batchWith(4)
        io.onSend = { SendBatchResult.Partial(1, UdpError.WouldBlock) }
        assertEquals(Flushed.Full, socket.flush(batch, flight, clock.at))
        assertEquals(3, batch.pending)
        assertEquals(1L, loopCounts.datagramsOut)
        assertIs<SocketHealth.Live>(socket.health())
    }

    @Test
    fun aDatagramsOwnErrorDropsThatDatagramAndSendsTheRest() {
        val batch = batchWith(3)
        var first = true
        io.onSend = { pending ->
            if (first) {
                first = false
                SendBatchResult.Partial(1, UdpError.PortUnreachable)
            } else {
                assertEquals(1, pending)
                SendBatchResult.AllTaken
            }
        }
        assertEquals(Flushed.Sent, socket.flush(batch, flight, clock.at))
        assertEquals(0, batch.pending)
        assertIs<SocketHealth.Live>(socket.health())
    }

    /**
     * The kernel's network memory ran out (ENOBUFS): each refused datagram is that datagram's alone, counted refused and
     * recorded as the loop's, and the send goes on with the next, never closing the socket; every datagram of the batch is
     * either handed to the kernel or counted refused, none stays behind and none is sent twice.
     */
    @Test
    fun aRefusalForWantOfNetworkMemoryLosesOnlyThatDatagramAndEveryDatagramIsAccountedFor() {
        val batch = batchWith(5)
        var calls = 0
        io.onSend = { pending ->
            calls++
            // The 1st datagram goes, the 2nd and 3rd are refused for memory, the last two go.
            when (calls) {
                1 -> SendBatchResult.Partial(1, UdpError.NoBufferSpace)
                2 -> SendBatchResult.Partial(0, UdpError.NoBufferSpace)
                else -> {
                    assertEquals(2, pending)
                    SendBatchResult.AllTaken
                }
            }
        }
        assertEquals(Flushed.Sent, socket.flush(batch, flight, clock.at))
        assertEquals(0, batch.pending)
        assertEquals(3, calls)
        assertEquals(3L, loopCounts.datagramsOut, "the refused datagrams were not handed to the kernel, the others were")
        assertIs<SocketHealth.Live>(socket.health())
    }

    /** The Android case: an unnamed platform error while the channel reports closed. */
    @Test
    fun anUnnamedErrorOnAClosedSocketEndsItOnTheLoopsFlush() {
        io.probeAnswer = SocketProbe.Closed
        io.onSend = { SendBatchResult.Partial(0, unnamed) }
        val batch = batchWith(2)
        assertEquals(Flushed.Dead, socket.flush(batch, flight, clock.at))
        assertEquals(0, batch.pending)
        assertSame(unnamed.thrown, assertIs<SocketFault.Unnamed>(deadFault()).thrown)
    }

    @Test
    fun theSameFaultOnACallersInPlaceSendEndsTheSocketToo() {
        io.probeAnswer = SocketProbe.Closed
        io.onSend = { SendBatchResult.Partial(0, unnamed) }
        val lane = assertIs<CallerSend>(socket.takeLane())
        lane.batch.commit(100, 0L, com.ditchoom.quic.quiche.SendTarget.ConnectedPeer)
        assertEquals(LaneSent.SocketDied, socket.sendInPlace(lane, flight, clock.at))
        assertIs<SocketHealth.Dead>(socket.health())
    }

    /** The first refusal reaches the loop whichever thread's send drew it, once; the loop hands it to the connection. */
    @Test
    fun theFirstRefusalOfACallersInPlaceSendWakesTheLoopWithNewsTakenOnce() {
        io.onSend = { SendBatchResult.Partial(0, UdpError.PermissionDenied) }
        assertEquals(SleepPlan.Await, port.beginSleep(NextDue.None))
        port.endSleep()
        val lane = assertIs<CallerSend>(socket.takeLane())
        lane.batch.commit(100, 0L, com.ditchoom.quic.quiche.SendTarget.ConnectedPeer)
        socket.sendInPlace(lane, flight, clock.at)

        assertEquals(SleepPlan.Skip, port.beginSleep(NextDue.None), "the loop runs a pass for the news")
        port.endSleep()
        assertEquals(RefusalNews.Due, socket.ledger.takeNews())
        assertEquals(RefusalNews.None, socket.ledger.takeNews())

        socket.flush(batchWith(1), flight, clock.at)
        assertEquals(RefusalNews.None, socket.ledger.takeNews(), "a later refusal is not news")
        assertEquals(SleepPlan.Await, port.beginSleep(NextDue.None))
    }

    @Test
    fun theFirstRefusalOfTheLoopsFlushIsNewsWithoutAWake() {
        io.onSend = { SendBatchResult.Partial(0, UdpError.HostUnreachable) }
        socket.flush(batchWith(2), flight, clock.at)

        assertEquals(SleepPlan.Await, port.beginSleep(NextDue.None), "the loop is in its pass already")
        assertEquals(RefusalNews.Due, socket.ledger.takeNews())
    }

    @Test
    fun aSocketTheNetworkTookFromFirstHasNoRefusalNews() {
        socket.flush(batchWith(1), flight, clock.at)
        io.onSend = { SendBatchResult.Partial(0, UdpError.PermissionDenied) }
        socket.flush(batchWith(1), flight, clock.at)

        assertEquals(RefusalNews.None, socket.ledger.takeNews())
    }

    @Test
    fun theSameFaultOnAReceiveEndsTheSocketToo() {
        io.probeAnswer = SocketProbe.Closed
        socket.receiveFailed(unnamed)
        assertIs<SocketFault.Unnamed>(deadFault())
        assertEquals(1L, loopCounts.receiveFailures)
    }

    @Test
    fun aClosedSocketIsTheEndWhateverTheProbeSays() {
        io.onSend = { SendBatchResult.Partial(0, UdpError.SocketClosed) }
        assertEquals(Flushed.Dead, socket.flush(batchWith(1), flight, clock.at))
        assertSame(SocketFault.Closed, deadFault())
    }

    /** A second socket's probe behind the dead one's datagrams is what finds the connection a new path. */
    @Test
    fun aDeadSocketLosesItsOwnDatagramsAndTheOnesBehindThemStillLeave() {
        var calls = 0
        io.onSend = { if (calls++ < 2) SendBatchResult.Partial(0, UdpError.SocketClosed) else SendBatchResult.AllTaken }
        val batch = batchWith(3)
        assertEquals(Flushed.Dead, socket.flush(batch, flight, clock.at))
        assertEquals(0, batch.pending)
        assertEquals(1L, loopCounts.datagramsOut)
    }

    /** A send that was under way on the old socket finds it dead after another one carries: that one is not blamed. */
    @Test
    fun aFailureSeenOnASocketThatNoLongerCarriesIsNotTheNewOnes() {
        io.onSend = {
            socket.replaced(SocketTicket.FIRST.next())
            SendBatchResult.Partial(0, UdpError.SocketClosed)
        }
        socket.flush(batchWith(1), flight, clock.at)
        assertIs<SocketHealth.Live>(socket.health())
        assertEquals(0, died.runs)
    }

    /** A connection to one peer that ended with its network refuses each send as "no network": only its probe says it is gone. */
    @Test
    fun aSocketThatRefusesForWantOfANetworkIsLostOnlyWhereAnotherCanReplaceItAndItSaysItIsClosed() {
        val replaced = SendPort(io, port, lanes, died, loopCounts, callerCounts, onLoss = OnSocketLoss.Replaced)
        io.onSend = { SendBatchResult.Partial(0, UdpError.NetworkUnreachable) }
        replaced.flush(batchWith(1), flight, clock.at)
        assertIs<SocketHealth.Live>(replaced.health(), "an open socket: the network may come back to it")
        io.probeAnswer = SocketProbe.Closed
        replaced.flush(batchWith(1), flight, clock.at)
        assertIs<SocketHealth.Dead>(replaced.health())
        socket.flush(batchWith(1), flight, clock.at)
        assertIs<SocketHealth.Live>(socket.health(), "nothing can replace it: the idle timeout judges")
    }

    @Test
    fun aSocketThatRefusesEveryDatagramWithAnUnnamedErrorIsOfferedTheNextOne() {
        io.onSend = { SendBatchResult.Partial(0, unnamed) }
        repeat(100) { assertEquals(Flushed.Sent, socket.flush(batchWith(1), flight, clock.at)) }
        assertIs<SocketHealth.Live>(socket.health())
    }

    @Test
    fun theLoopIsToldOnceHoweverManyPathsSeeTheSocketDie() {
        io.onSend = { SendBatchResult.Partial(0, UdpError.SocketClosed) }
        socket.flush(batchWith(1), flight, clock.at)
        socket.flush(batchWith(1), flight, clock.at)
        socket.receiveFailed(UdpError.SocketClosed)
        port.runWork()
        assertEquals(1, died.runs)
    }

    @Test
    fun aFullSocketHandsTheCallersLaneToTheLoopWhichFinishesIt() {
        val lane = assertIs<CallerSend>(socket.takeLane())
        repeat(3) { lane.batch.commit(100, 0L, com.ditchoom.quic.quiche.SendTarget.ConnectedPeer) }
        io.onSend = { SendBatchResult.Partial(1, UdpError.WouldBlock) }
        assertEquals(LaneSent.Deferred, socket.sendInPlace(lane, flight, clock.at))
        assertEquals(1L, callerCounts.datagramsInPlace)
        assertEquals(1L, callerCounts.sendsDeferred)
        assertEquals(1, lanes.pool.available())

        port.runWork()
        assertEquals(true, socket.hasWaiting())
        io.onSend = { SendBatchResult.AllTaken }
        assertEquals(Flushed.Sent, socket.flushWaiting(flight, clock.at))
        assertEquals(false, socket.hasWaiting())
        assertEquals(2, lanes.pool.available())
        assertEquals(0, lane.batch.pending)
    }

    /**
     * A datagram the socket refuses for want of room is recorded refused and the gate closed; the send that takes it
     * later opens the gate and records it handed off, with how long it waited since its connection wrote it.
     */
    @Test
    fun aDatagramRefusedForWantOfRoomIsRecordedRefusedThenHandedOffWithItsWait() {
        val batch = batchWith(2, writtenNanos = 1_000L)
        batch.storage.putLong(batch.offsetOf(1) + 92, 0x0102030405060708L)
        clock.at = Nanos(1_500L)
        io.onSend = { SendBatchResult.Partial(1, UdpError.WouldBlock) }
        assertEquals(Flushed.Full, socket.flush(batch, flight, clock.at))
        clock.at = Nanos(138_001_000L)
        io.onSend = { SendBatchResult.AllTaken }
        assertEquals(Flushed.Sent, socket.flush(batch, flight, clock.at))
        assertEquals(
            listOf(
                "1500 HandOff Sent 100 held 500",
                "1500 HandOff WouldBlock 100 held 500",
                "1500 SendGate Full 1",
                "138001000 SendGate Open 1",
                "138001000 HandOff Sent 100 held 138000000",
            ),
            flight.lines(),
        )
        // Memory written little-endian, as on every target the core runs on: the tag reads its last byte first.
        assertEquals(0x0807060504030201L, flight.aAt(4), "the hand-off names its datagram by its last eight bytes")
        assertEquals(flight.aAt(1), flight.aAt(4), "the refusal and the hand-off name the same datagram")
    }

    /** A datagram's own error is recorded as that error, and the gate, which only room closes, stays open. */
    @Test
    fun aDatagramsOwnErrorIsRecordedAsItsOutcomeAndLeavesTheGateOpen() {
        val batch = batchWith(2, writtenNanos = 10L)
        clock.at = Nanos(20L)
        var first = true
        io.onSend = {
            if (first) {
                first = false
                SendBatchResult.Partial(0, UdpError.PortUnreachable)
            } else {
                SendBatchResult.AllTaken
            }
        }
        assertEquals(Flushed.Sent, socket.flush(batch, flight, clock.at))
        assertEquals(listOf("20 HandOff PortUnreachable 100 held 10", "20 HandOff Sent 100 held 10"), flight.lines())
    }

    /**
     * A caller's in-place send is recorded in the ring it sends with, its connection's; the loop that finishes the lane
     * records the hand-off in its own, with the whole wait since the write.
     */
    @Test
    fun aCallersRefusalIsRecordedInItsRingAndTheLoopsHandOffInTheLoops() {
        val lane = assertIs<CallerSend>(socket.takeLane())
        repeat(2) { lane.batch.commit(100, 100L, com.ditchoom.quic.quiche.SendTarget.ConnectedPeer) }
        clock.at = Nanos(200L)
        io.onSend = { SendBatchResult.Partial(1, UdpError.WouldBlock) }
        assertEquals(LaneSent.Deferred, socket.sendInPlace(lane, flight, clock.at))
        port.runWork()
        val loopFlight = FlightRing(16)
        clock.at = Nanos(5_000_100L)
        io.onSend = { SendBatchResult.AllTaken }
        assertEquals(Flushed.Sent, socket.flushWaiting(loopFlight, clock.at))
        assertEquals(
            listOf("200 HandOff Sent 100 held 100", "200 HandOff WouldBlock 100 held 100", "200 SendGate Full 1"),
            flight.lines(),
        )
        assertEquals(listOf("5000100 SendGate Open 1", "5000100 HandOff Sent 100 held 5000000"), loopFlight.lines())
    }
}

/** Each record as `<nanos> <kind> <detail>`: a hand-off's outcome, length and wait, the gate's state and pending count. */
private fun FlightRing.lines(): List<String> =
    (0 until size).map { i ->
        when (kindAt(i)) {
            FlightKind.HandOff -> "${nanosAt(i)} HandOff ${HandOffOutcome.entries[subAt(i)]} ${lengthAt(i)} held ${nanosAt(i) - bAt(i)}"
            FlightKind.SendGate -> "${nanosAt(i)} SendGate ${GateState.entries[subAt(i)]} ${aAt(i)}"
            else -> "${nanosAt(i)} ${kindAt(i)}"
        }
    }
