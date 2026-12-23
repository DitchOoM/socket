package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client's socket whose reads fail with an error that has no name, while it says it is open: a hint. The connection's own timers
 * judge what is lost, and the socket is read less and less often, on the loop's clock, until a datagram comes.
 */
class ClientReceivePauseTests {
    private val unnamed = UdpError.Unnamed(Thrown(IllegalStateException()))
    private val io = FakeIo()
    private val poller = FakePoller()
    private var left = 0
    private val rig = ConnRig(io = io, poller = poller, onLeft = Runnable { left++ })

    private fun readsUntil(end: Duration): List<Duration> {
        val reads = ArrayList<Duration>()
        io.onReceive = { reads += rig.clock.at.value.nanoseconds }
        var at = rig.clock.at.value
        while (at <= end.inWholeNanoseconds) {
            rig.pass(at)
            at = rig.clock.at.value + 1.milliseconds.inWholeNanoseconds
        }
        return reads
    }

    @Test
    fun aSocketThatFailsEveryReadIsReadLessAndLessOftenAndTheConnectionGoesOn() {
        io.receiveAnswer = ReceiveBatchResult.Failed(unnamed)
        assertEquals(listOf(0, 10, 30, 70, 150, 310, 630, 1270, 2270, 3270).map { it.milliseconds }, readsUntil(4.seconds))
        assertTrue(poller.watched.isEmpty(), "a resting socket is off the poller, which would report it at once again")
        assertEquals(0, left, "the connection still runs")
    }

    @Test
    fun aSocketThatReadsAgainIsWatchedAgain() {
        io.receiveAnswer = ReceiveBatchResult.Failed(unnamed)
        readsUntil(100.milliseconds)
        io.receiveAnswer = ReceiveBatchResult.Nothing
        readsUntil(200.milliseconds)
        assertEquals(1, poller.watched.size)
        assertEquals(0, left)
    }
}
