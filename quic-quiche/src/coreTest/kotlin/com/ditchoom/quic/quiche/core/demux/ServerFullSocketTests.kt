package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose socket takes no more, with an answer waiting and datagrams unread: it stops reading, and its loop sleeps until there is room, however
 * long that takes. The loop here runs as a real one does: again at once while its poller would report a socket or its io holds datagrams.
 */
class ServerFullSocketTests {
    /** quiche that writes the versions it speaks. */
    private class NegotiatingApi(
        real: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by real {
        override fun negotiateVersion(
            scidAddr: Long,
            scidLen: Int,
            dcidAddr: Long,
            dcidLen: Int,
            outAddr: Long,
            outLen: Int,
        ): Int = 40
    }

    private fun ServerRig.asked(times: Int) =
        repeat(times) { io.arrive(ServerRig.initial(Random(it).nextBytes(8), version = 0x1a2a3a4a), ServerRig.peer(it)) }

    /**
     * Runs the loop until [end]: at each time it says it is due, at once while the poller has something to report, and [PASS] later at the soonest, as
     * a pass takes time. How many passes that took.
     */
    private fun ServerRig.runUntil(
        end: Duration,
        each: (Duration) -> Unit = {},
    ): Int {
        var passes = 0
        var at = clock.at.value.nanoseconds
        while (at <= end) {
            clock.at = Nanos(at.inWholeNanoseconds)
            each(at)
            val due = pass(at.inWholeNanoseconds).fold({ Duration.INFINITE }, { it.nanoseconds })
            passes++
            val readable = io.unread > 0 && (poller.watched - poller.notRead).isNotEmpty()
            val writable = !io.sendBufferFull && poller.awaitingRoom.isNotEmpty()
            val next = if (readable || writable) at else due
            at = maxOf(next, at + PASS)
        }
        return passes
    }

    @Test
    fun aFullSocketWithDatagramsUnreadCostsAHandfulOfPassesHoweverLongItStaysFull() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(10.milliseconds)
        rig.asked(times = 3)
        val passes = rig.runUntil(10.seconds)
        assertEquals(3, rig.io.unread, "a full socket stops the reading")
        assertTrue(passes <= 5, "$passes passes in ten seconds")
    }

    @Test
    fun onceThereIsRoomTheAnswersLeaveAndTheReadingGoesOn() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(10.milliseconds)
        rig.asked(times = 3)
        rig.runUntil(1.seconds)
        rig.io.sendBufferFull = false
        rig.runUntil(1.seconds + 10.milliseconds)
        assertEquals(0, rig.io.unread)
        assertEquals(4, rig.io.sent.size)
        // Read as before: nothing but the poller tells of the next datagram.
        rig.asked(times = 1)
        rig.runUntil(1.seconds + 20.milliseconds)
        assertEquals(5, rig.io.sent.size)
        assertTrue(rig.poller.notRead.isEmpty() && rig.poller.awaitingRoom.isEmpty())
    }

    /** Datagrams the io holds are told by no poller: the loop itself comes back for them at once, but not while nothing is read. */
    @Test
    fun datagramsTheIoHoldsDoNotKeepAFullServerAwakeAndAreReadOnceThereIsRoom() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.holdsBacklog = true
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(10.milliseconds)
        rig.asked(times = 3)
        val passes = rig.runUntil(10.seconds)
        assertTrue(passes <= 5, "$passes passes in ten seconds")
        rig.io.sendBufferFull = false
        rig.runUntil(10.seconds + 10.milliseconds)
        assertEquals(0, rig.io.unread)
        assertEquals(4, rig.io.sent.size)
    }

    /** The end of a read pause puts the socket back on the poller, which reads it from then on unless it is told again. */
    @Test
    fun aReadPauseThatEndsWhileTheSocketIsFullDoesNotStartTheReading() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.failsWith = ReceiveBatchResult.Failed(UdpError.Unnamed(Thrown(IllegalStateException())))
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(Duration.ZERO)
        rig.io.failsWith = null
        rig.asked(times = 3)
        // One pass at the pause's end, 10 ms, and none after it.
        val passes = rig.runUntil(10.seconds)
        assertTrue(passes <= 5, "$passes passes in ten seconds")
        rig.io.sendBufferFull = false
        rig.runUntil(10.seconds + 10.milliseconds)
        assertEquals(0, rig.io.unread)
        assertEquals(4, rig.io.sent.size)
    }

    @Test
    fun aServerThatClosesWithAFullSocketSleepsUntilThereIsRoomAndThenStops() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(10.milliseconds)
        rig.asked(times = 3)
        rig.demux.beginShutdown()
        val passes = rig.runUntil(10.seconds)
        assertTrue(passes <= 5, "$passes passes in ten seconds")
        rig.io.sendBufferFull = false
        rig.runUntil(10.seconds + 10.milliseconds)
        assertEquals(ServerPhase.Stopped, rig.demux.phase())
        assertTrue(BoundedIo.CLOSED in rig.io.events.toList(), "the socket is closed")
    }

    /** The last answers have the close's own time to leave, no more: a socket that never takes anything again does not keep the server for ever. */
    @Test
    fun aServerThatClosesWithASocketThatStaysFullStopsAtItsDrainBoundAndCountsWhatCouldNotLeave() {
        val rig = ServerRig(NegotiatingApi())
        rig.io.sendBufferFull = true
        rig.asked(times = 1)
        rig.runUntil(10.milliseconds)
        rig.demux.beginShutdown()
        val passes = rig.runUntil(1.minutes)
        assertTrue(BoundedIo.CLOSED in rig.io.events.toList(), "the socket is closed")
        assertEquals(1L, rig.counts.datagramsUnsent)
        assertTrue(passes <= 8, "$passes passes in a minute")
    }

    private companion object {
        val PASS = 10_000.nanoseconds
    }
}
